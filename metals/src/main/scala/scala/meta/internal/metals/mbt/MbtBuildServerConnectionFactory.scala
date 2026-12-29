package scala.meta.internal.metals.mbt

import scala.concurrent.ExecutionContextExecutorService
import scala.concurrent.Future
import scala.concurrent.Promise

import scala.meta.internal.bsp.ConnectionBspStatus
import scala.meta.internal.metals.Cancelable
import scala.meta.internal.metals.DismissedNotifications
import scala.meta.internal.metals.MetalsBuildClient
import scala.meta.internal.metals.MetalsBuildServer
import scala.meta.internal.metals.MetalsServerConfig
import scala.meta.internal.metals.OutOfMemory
import scala.meta.internal.metals.ScalaVersionSelector
import scala.meta.internal.metals.Trace
import scala.meta.internal.metals.WorkDoneProgress
import scala.meta.internal.metals.buildserver.BuildServerConnectionFactory
import scala.meta.internal.metals.buildserver.InProcessConnection
import scala.meta.internal.metals.buildserver.InProcessEndpoint
import scala.meta.internal.metals.clients.language.ConfiguredLanguageClient
import scala.meta.io.AbsolutePath

import ch.epfl.scala.bsp4j.BuildClient

abstract class MbtBuildServerConnectionFactory(
    workspace: AbsolutePath,
    buildClient: MetalsBuildClient,
    languageClient: ConfiguredLanguageClient,
    config: MetalsServerConfig,
    requestTimeOutNotification: DismissedNotifications#Notification,
    reconnectNotification: DismissedNotifications#Notification,
    bspStatusOpt: Option[ConnectionBspStatus],
    workDoneProgress: WorkDoneProgress,
    scalaVersionSelector: ScalaVersionSelector,
    debugStarter: Option[MbtDebugSessionStarter] = None,
) extends BuildServerConnectionFactory(
      projectRoot = workspace,
      bspTraceRoot = workspace,
      localClient = buildClient,
      languageClient = languageClient,
      requestTimeOutNotification = requestTimeOutNotification,
      reconnectNotification = reconnectNotification,
      config = config,
      serverName = "MBT",
      bspStatusOpt = bspStatusOpt,
      supportsWrappedSources = None,
      workDoneProgress = workDoneProgress,
    ) {

  protected def mbtBuild(): MbtBuild

  /**
   * MBT runs in the Metals process, so instead of going through JSON-RPC we
   * call it directly. Serializing its responses could take gigabytes of
   * memory for big workspaces, since each target's classpath would be written
   * out in full, while in memory all targets share the same data.
   */
  override protected def connect()(using
      ec: ExecutionContextExecutorService
  ): Future[InProcessConnection] =
    OutOfMemory.future(connectInProcess())

  private def connectInProcess()(using
      ExecutionContextExecutorService
  ): InProcessConnection = {
    def eagerBuild() = {
      val updatedBuild = mbtBuild()
      if (updatedBuild.isEmpty) MbtBuild.fromWorkspace(workspace)
      else updatedBuild
    }
    val server =
      new MbtBuildServer(
        workspace,
        eagerBuild,
        scalaVersionSelector,
        debugStarter,
      )
    val (serverProxy, clientProxy) = InProcessEndpoint.connect(
      server,
      classOf[MetalsBuildServer],
      buildClient,
      classOf[BuildClient],
      Trace.setupTracePrinter("BSP", workspace),
    )
    server.onConnectWithClient(clientProxy)
    val finished = Promise[Unit]()
    val cancel = Cancelable { () =>
      server.onConnectWithClient(null)
      finished.trySuccess(())
    }
    InProcessConnection(serverName, serverProxy, List(cancel), finished)
  }

}
