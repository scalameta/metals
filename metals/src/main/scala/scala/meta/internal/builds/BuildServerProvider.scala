package scala.meta.internal.builds

import scala.annotation.nowarn
import scala.concurrent.Future

import scala.meta.internal.bsp.BspConfigGenerationStatus
import scala.meta.internal.bsp.BspConfigGenerationStatus.*
import scala.meta.internal.metals.Cancelable
import scala.meta.internal.metals.CancelableFuture
import scala.meta.internal.metals.Messages
import scala.meta.internal.metals.StatusBar
import scala.meta.io.AbsolutePath

/**
 * Helper trait for build tools that also implement bsp
 */
trait BuildServerProvider extends BuildTool {

  /**
   * Method used to generate a bsp config file for the build
   * tool if one doesn't exist yet.
   */
  @nowarn("msg=parameter statusBar in method generateBspConfig is never used")
  def generateBspConfig(
      workspace: AbsolutePath,
      systemProcess: List[String] => CancelableFuture[
        BspConfigGenerationStatus
      ],
      statusBar: StatusBar,
  ): CancelableFuture[BspConfigGenerationStatus] =
    createBspFileArgs(workspace).map(systemProcess).getOrElse {
      CancelableFuture(
        Future.successful(
          Failed(Right(Messages.NoBspSupport.toString()))
        ),
        Cancelable.empty,
      )
    }

  def shouldRegenerateBspJson(currentVersion: String, workspace: AbsolutePath) =
    false

  /**
   * Args necessary for build tool to generate the bsp config file
   * if the build tool workspace supports BSP. Many times this is
   * limited by the version of the build tool that introduces BSP support.
   */
  protected def createBspFileArgs(workspace: AbsolutePath): Option[List[String]]

}
