package scala.meta.internal.metals

import scala.concurrent.ExecutionContext
import scala.concurrent.Future

import scala.meta.infra.FeatureFlagProvider
import scala.meta.internal.metals.MetalsEnrichments.*
import scala.meta.internal.metals.clients.language.MetalsLanguageClient
import scala.meta.internal.metals.config.UserConfiguration

import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import org.eclipse.lsp4j

class UserConfigurationSync(
    initializeParams: lsp4j.InitializeParams,
    languageClient: MetalsLanguageClient,
    clientConfig: ClientConfiguration,
    featureFlags: FeatureFlagProvider,
)(using ExecutionContext) {
  private val section = "metals"
  private val supportsConfiguration: Boolean = (for {
    capabilities <- Option(initializeParams.getCapabilities)
    workspace <- Option(capabilities.getWorkspace)
    out <- Option(workspace.getConfiguration())
  } yield out.booleanValue()).getOrElse(false)

  def initSyncUserConfiguration(
      services: List[MetalsLspService]
  ): Future[Unit] =
    optSyncUserConfiguration(
      services,
      folder =>
        newConfig => {
          val _ = folder.setUserConfig(newConfig)
          Future.unit
        },
      nullAsEmpty = true,
    ).getOrElse(Future.successful(()))

  def onDidChangeConfiguration(
      params: lsp4j.DidChangeConfigurationParams,
      services: List[MetalsLspService],
  ): Future[Unit] =
    optSyncUserConfiguration(
      services,
      folder => newConfig => folder.onUserConfigUpdate(newConfig),
      nullAsEmpty = false,
    )
      .orElse {
        val fullJson =
          params.getSettings.asInstanceOf[JsonElement].getAsJsonObject
        val metalsSection =
          Option(fullJson.getAsJsonObject(section)).getOrElse(new JsonObject())
        for {
          newConfig <- userConfigFrom(metalsSection)
        } yield Future
          .sequence(services.map(_.onUserConfigUpdate(newConfig)))
          .ignoreValue
      }
      .getOrElse(Future.successful(()))

  private def optSyncUserConfiguration(
      services: List[MetalsLspService],
      consume: MetalsLspService => UserConfiguration => Future[Unit],
      nullAsEmpty: Boolean,
  ): Option[Future[Unit]] =
    Option.when(supportsConfiguration) {
      val items = services.map { service =>
        val configItem = new lsp4j.ConfigurationItem()
        configItem.setScopeUri(service.path.toURI.toString())
        configItem.setSection(section)
        configItem
      }
      val params = new lsp4j.ConfigurationParams(items.asJava)
      for {
        items <- languageClient.configuration(params).asScala
        res <- Future
          .sequence(
            items.asScala.toList.zip(services).map {
              case (null | _: JsonNull, _) if !nullAsEmpty =>
                Future.successful(())
              case (item, folder) =>
                // IntelliJ answers `null` when it has no settings. On init we
                // still need the defaults, or `userConfigPromise` never completes.
                val json = item match {
                  case null | _: JsonNull => new JsonObject()
                  case other =>
                    other.asInstanceOf[JsonElement].getAsJsonObject()
                }
                userConfigFrom(json)
                  .map(consume(folder))
                  .getOrElse(Future.successful(()))
            }
          )
          .ignoreValue
      } yield res
    }

  private def userConfigFrom(
      json: JsonObject
  ): Option[UserConfiguration] =
    UserConfiguration.fromJson(
      json,
      clientConfig,
      featureFlags = featureFlags,
    ) match {
      case Left(errors) =>
        errors.foreach { error => scribe.error(s"config error: $error") }
        None
      case Right(newUserConfig) =>
        scribe.debug("New user configuration: " + newUserConfig)
        Some(newUserConfig)
    }
}
