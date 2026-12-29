package scala.meta.internal.metals.mbt.importer

import java.nio.file.Files
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.util.Success
import scala.util.Try

import scala.meta.internal.builds.BazelBuildTool
import scala.meta.internal.builds.Digest.Status
import scala.meta.internal.builds.WorkspaceLoadedStatus
import scala.meta.internal.metals.Confirmation
import scala.meta.internal.metals.Messages
import scala.meta.internal.metals.MetalsEnrichments.*
import scala.meta.internal.metals.OutOfMemory
import scala.meta.internal.metals.Tables
import scala.meta.internal.metals.clients.language.MetalsLanguageClient
import scala.meta.internal.metals.config.UserConfiguration
import scala.meta.internal.metals.mbt.MbtBuild
import scala.meta.io.AbsolutePath

/**
 * Manages the lifecycle of MBT importers.
 */
final class MbtImport(
    workspace: AbsolutePath,
    languageClient: MetalsLanguageClient,
    tables: Tables,
    userConfig: () => UserConfiguration,
)(using ExecutionContext) {

  private lazy val notification = tables.dismissedNotifications.MbtImportChanges

  private sealed trait ProviderResult
  private object ProviderResult {
    case class Imported(build: Option[MbtBuild]) extends ProviderResult
    case object Cancelled extends ProviderResult
    case object Failed extends ProviderResult
  }

  /**
   * Calls [[MbtImportProvider.extract]] on every provider, reads their output
   * files, merges the results and writes `.metals/mbt.json`.
   */
  def runUnconditionally(
      providers: List[MbtImportProvider],
      isImportInProcess: AtomicBoolean,
  ): Future[WorkspaceLoadedStatus] = {
    if (providers.isEmpty) {
      scribe.warn("mbt-import: no importers available, skipping")
      Future.successful(WorkspaceLoadedStatus.Installed)
    } else if (isImportInProcess.compareAndSet(false, true)) {
      Future
        .sequence(providers.map(runProvider))
        .flatMap { results =>
          OutOfMemory.future(mergeResults(results))
        }
        .recover {
          case ex @ OutOfMemory(_) =>
            scribe.error("mbt-import: ran out of memory", ex)
            languageClient.showMessage(
              Messages.ImportOutOfMemory.params(
                namespaces = 0,
                isBazel = providers.exists(_.name == BazelBuildTool.name),
              )
            )
            throw ex
          case ex =>
            scribe.error("mbt-import: unexpected error during extraction", ex)
            languageClient.showMessage(Messages.ImportProjectFailed)
            WorkspaceLoadedStatus.Failed(-1)
        }
        .andThen { _ => isImportInProcess.set(false) }
    } else {
      languageClient.showMessage(Messages.ImportAlreadyRunning)
      Future.successful {
        WorkspaceLoadedStatus.Dismissed
      }
    }
  }

  private def mergeResults(
      results: List[ProviderResult]
  ): WorkspaceLoadedStatus = {
    val builds = results.collect { case ProviderResult.Imported(Some(build)) =>
      build
    }
    if (builds.nonEmpty) {
      val merged = builds.foldLeft(MbtBuild.empty)(MbtBuild.merge)
      writeOutput(merged)
      WorkspaceLoadedStatus.Installed
    } else if (results.contains(ProviderResult.Failed)) {
      languageClient.showMessage(Messages.ImportProjectFailed)
      WorkspaceLoadedStatus.Failed(-1)
    } else if (results.contains(ProviderResult.Cancelled)) {
      WorkspaceLoadedStatus.Cancelled
    } else {
      WorkspaceLoadedStatus.Failed(-1)
    }
  }

  private def runProvider(
      provider: MbtImportProvider
  ): Future[ProviderResult] = {
    provider
      .extract(workspace)
      .flatMap { _ =>
        OutOfMemory.future {
          val maybeBuild =
            Try(
              MbtBuild.fromFile(provider.outputPath(workspace).toNIO)
            ).toOption
              .filter(!_.isEmpty)
          ProviderResult.Imported(maybeBuild)
        }
      }
      .recover {
        case _: CancellationException =>
          scribe.info(s"mbt-import: provider '${provider.name}' was cancelled")
          ProviderResult.Cancelled
        // reported once for all the providers
        case ex @ OutOfMemory(_) => throw ex
        case ex =>
          scribe.error(s"mbt-import: provider '${provider.name}' failed", ex)
          ProviderResult.Failed
      }
  }

  /**
   * Serializes a merged [[MbtBuild]] to `.metals/mbt.json`.
   */
  private def writeOutput(build: MbtBuild): Unit = {
    val metalsDir = workspace.resolve(".metals")
    Files.createDirectories(metalsDir.toNIO)
    val outputFile = metalsDir.resolve("mbt.json")
    Files.writeString(outputFile.toNIO, MbtBuild.toJson(build))
    scribe.info("mbt-import: wrote .metals/mbt.json")
  }

  /**
   * Like [[runUnconditionally]] but first checks whether the build digest has
   * changed and prompts the user for confirmation when auto-import is disabled.
   */
  def runIfApproved(
      providers: List[MbtImportProvider],
      isImportInProcess: AtomicBoolean,
  ): Future[WorkspaceLoadedStatus] = {
    computeDigest(providers) match {
      case None =>
        scribe.debug(
          "mbt-import: no digest available, running unconditionally"
        )
        runUnconditionally(providers, isImportInProcess)
      case Some(digest) =>
        oldImportResult(digest) match {
          case Some(result @ WorkspaceLoadedStatus.Duplicate(s))
              if s == Status.Installed || s == Status.Rejected =>
            scribe.info(
              s"mbt-import: skipping import with status '${result.name}'"
            )
            Future.successful(result)
          case Some(WorkspaceLoadedStatus.Dismissed) =>
            scribe.info(
              "mbt-import: skipping import, notifications are dismissed"
            )
            Future.successful(WorkspaceLoadedStatus.Dismissed)
          case _ =>
            val run =
              if (userConfig().shouldAutoImportNewProject) {
                runUnconditionally(providers, isImportInProcess)
              } else {
                scribe.debug("mbt-import: awaiting user response…")
                for {
                  response <- requestImport(providers, digest)
                  result <-
                    if (response.isYes)
                      runUnconditionally(providers, isImportInProcess)
                    else {
                      notification.dismiss(2, TimeUnit.MINUTES)
                      Future.successful(WorkspaceLoadedStatus.Rejected)
                    }
                } yield result
              }
            run.andThen { case Success(status) =>
              status.toChecksumStatus.foreach(
                tables.digests.setStatus(digest, _)
              )
            }
        }
    }
  }

  private def computeDigest(
      providers: List[MbtImportProvider]
  ): Option[String] = {
    val parts = providers.flatMap(_.digest(workspace))
    Option.when(parts.size == providers.size)(parts.mkString("|"))
  }

  private def oldImportResult(
      digest: String
  ): Option[WorkspaceLoadedStatus] = {
    if (notification.isDismissed) {
      Some(WorkspaceLoadedStatus.Dismissed)
    } else {
      tables.digests.last().collect {
        case d if d.md5 == digest =>
          WorkspaceLoadedStatus.Duplicate(d.status)
      }
    }
  }

  private def requestImport(
      providers: List[MbtImportProvider],
      digest: String,
  ): Future[Confirmation] = {
    tables.digests.setStatus(digest, Status.Requested)
    val displayName = s"MBT (${providers.map(_.name).mkString(", ")})"
    val hasMbtJson = workspace.resolve(".metals/mbt.json").isFile
    val (params, yes) =
      if (hasMbtJson)
        Messages.ImportBuildChanges.params(displayName) ->
          Messages.ImportBuildChanges.yes
      else
        Messages.ImportBuild.params(displayName) ->
          Messages.ImportBuild.yes

    languageClient
      .showMessageRequest(params)
      .asScala
      .map { item =>
        if (item == Messages.dontShowAgain) notification.dismissForever()
        Confirmation.fromBoolean(item == yes)
      }
  }
}
