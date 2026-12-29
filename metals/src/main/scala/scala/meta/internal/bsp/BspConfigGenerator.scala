package scala.meta.internal.bsp

import java.nio.file.Files
import java.nio.file.StandardCopyOption

import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.util.control.NonFatal

import scala.meta.internal.bsp.BspConfigGenerationStatus.*
import scala.meta.internal.builds.BuildServerProvider
import scala.meta.internal.builds.ShellRunner
import scala.meta.internal.metals.CancelableFuture
import scala.meta.internal.metals.Directories
import scala.meta.internal.metals.Messages.BspProvider
import scala.meta.internal.metals.MetalsEnrichments.*
import scala.meta.internal.metals.clients.language.MetalsLanguageClient
import scala.meta.internal.metals.config.UserConfiguration
import scala.meta.io.AbsolutePath

import org.eclipse.lsp4j.MessageActionItem

/**
 * Runs a process to create a .bsp entry for a given buildtool.
 */
final class BspConfigGenerator(
    workspace: AbsolutePath,
    languageClient: MetalsLanguageClient,
    shellRunner: ShellRunner,
    userConfig: () => UserConfiguration,
)(using ExecutionContext) {
  def runUnconditionally(
      buildTool: BuildServerProvider,
      args: List[String],
  ): CancelableFuture[BspConfigGenerationStatus] =
    shellRunner
      .run(
        s"${buildTool.buildServerName} bspConfig",
        args,
        buildTool.projectRoot,
        buildTool.redirectErrorOutput,
        userConfig().javaHome,
      )
      .map(BspConfigGenerationStatus.fromExitCode)
      .map {
        case Generated if buildTool.projectRoot != workspace =>
          try {
            val workspaceBspDirectory = workspace.resolve(Directories.bsp)
            workspaceBspDirectory.createDirectories()
            val buildToolBspDir = buildTool.projectRoot.resolve(Directories.bsp)
            val workspaceBspDir = workspaceBspDirectory.toNIO
            buildToolBspDir.list.foreach { file =>
              if (!file.isDirectory && file.isJson) {
                val to = workspaceBspDir.resolve(file.filename)
                Files.move(
                  file.toNIO,
                  to,
                  StandardCopyOption.REPLACE_EXISTING,
                ): Unit
              }
            }
            buildToolBspDir.deleteRecursively()
            Generated
          } catch {
            case NonFatal(e) =>
              val message = s"Could not move bsp config from project root: $e"
              scribe.error(message)
              Failed(message)
          }
        case status => status
      }

  def chooseBuildServerProvider(
      buildTools: List[BuildServerProvider]
  ): Future[Option[BuildServerProvider]] = {
    languageClient
      .showMessageRequest(
        BspProvider.params(buildTools),
        defaultTo = () => {
          val tool =
            buildTools
              .find(_.executableName == userConfig().targetBuildTool.toString)
              .orElse(buildTools.headOption)
              .getOrElse {
                throw new IllegalStateException("No build tool found")
              }
          languageClient.showMessage(BspProvider.notificationParams(tool))
          new MessageActionItem(tool.executableName)
        },
      )
      .asScala
      .map { choice =>
        buildTools.find(buildTool =>
          new MessageActionItem(buildTool.executableName) == choice
        )
      }
  }
}
