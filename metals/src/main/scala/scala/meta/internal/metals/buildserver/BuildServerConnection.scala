package scala.meta.internal.metals.buildserver

import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.util.Collections
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

import scala.annotation.nowarn
import scala.build.bsp.WrappedSourcesItem
import scala.build.bsp.WrappedSourcesParams
import scala.build.bsp.WrappedSourcesResult
import scala.concurrent.ExecutionContext
import scala.concurrent.ExecutionContextExecutorService
import scala.concurrent.Future
import scala.concurrent.Promise
import scala.concurrent.duration.FiniteDuration
import scala.reflect.ClassTag
import scala.util.Success

import scala.meta.internal.bsp.sync.SyncMode
import scala.meta.internal.bsp.sync.WorkspaceSyncParams
import scala.meta.internal.bsp.sync.WorkspaceSyncResult
import scala.meta.internal.builds.BazelBuildTool
import scala.meta.internal.builds.MillBuildTool
import scala.meta.internal.builds.SbtBuildTool
import scala.meta.internal.metals.CancelTokens
import scala.meta.internal.metals.Cancelable
import scala.meta.internal.metals.CancelableFuture
import scala.meta.internal.metals.ClosableOutputStream
import scala.meta.internal.metals.ConnectionProvider
import scala.meta.internal.metals.DismissedNotifications
import scala.meta.internal.metals.Messages
import scala.meta.internal.metals.MetalsBspException
import scala.meta.internal.metals.MetalsBuildServer
import scala.meta.internal.metals.MetalsEnrichments.*
import scala.meta.internal.metals.MetalsServerConfig
import scala.meta.internal.metals.MutableCancelable
import scala.meta.internal.metals.OutOfMemory
import scala.meta.internal.metals.ServerLivenessMonitor
import scala.meta.internal.metals.WorkDoneProgress
import scala.meta.internal.metals.bloop.BloopServers
import scala.meta.internal.metals.clients.language.ConfiguredLanguageClient
import scala.meta.internal.metals.logging.JvmRunEnvironmentNotSupported
import scala.meta.internal.metals.logging.LogOnce
import scala.meta.internal.metals.mbt.MbtBuildServer
import scala.meta.internal.metals.scalacli.ScalaCli
import scala.meta.internal.metals.utils.RequestRegistry
import scala.meta.internal.metals.utils.Timeout
import scala.meta.internal.pc.InterruptException
import scala.meta.internal.semver.SemVer
import scala.meta.io.AbsolutePath

import ch.epfl.scala.bsp4j.*
import org.eclipse.lsp4j.jsonrpc.JsonRpcException
import org.eclipse.lsp4j.jsonrpc.MessageIssueException

/**
 * An actively running and initialized BSP connection
 */
class BuildServerConnection private[metals] (
    setupConnection: () => Future[
      BuildServerConnection.LauncherConnection
    ],
    initialConnection: BuildServerConnection.LauncherConnection,
    languageClient: ConfiguredLanguageClient,
    requestTimeOutNotification: DismissedNotifications#Notification,
    reconnectNotification: DismissedNotifications#Notification,
    config: MetalsServerConfig,
    workspace: AbsolutePath,
    supportsWrappedSources: Boolean,
    progress: WorkDoneProgress,
)(using ExecutionContextExecutorService)
    extends Cancelable {

  private def logInfoInProdDebugInTests(message: => String): Unit = {
    if (MetalsServerConfig.isTesting) scribe.debug(message)
    else scribe.info(message)
  }

  private def timeout(minutes: Int) = Some(
    Timeout.default(FiniteDuration(minutes, TimeUnit.MINUTES))
  )

  @volatile private var connection = Future.successful(initialConnection)
  private def reestablishConnection(
      original: Future[BuildServerConnection.LauncherConnection]
  ) = {
    original.foreach(_.optLivenessMonitor.foreach(_.shutdown()))
    setupConnection()
  }

  val requestRegistry =
    new RequestRegistry(
      initialConnection.cancelables,
      languageClient,
      Some(requestTimeOutNotification),
    )

  private val isShuttingDown = new AtomicBoolean(false)
  private val onReconnection =
    new AtomicReference[BuildServerConnection => Future[Unit]](_ =>
      Future.successful(())
    )

  private val _version = new AtomicReference(initialConnection.version)

  def version: String = _version.get()

  // the name is set before when establishing connection
  def name: String = initialConnection.transport.serverName
  private def capabilities: BuildServerCapabilities =
    initialConnection.capabilities

  def isBloop: Boolean = name == BloopServers.name

  def isSbt: Boolean = name == SbtBuildTool.name

  def isMill: Boolean = name == MillBuildTool.bspName

  def isBazel: Boolean = name == BazelBuildTool.bspName

  def isScalaCLI: Boolean = ScalaCli.names(name)

  def isMbt: Boolean = MbtBuildServer.isMbtServer(name)

  def supportsLazyClasspathResolution: Boolean =
    capabilities.getJvmCompileClasspathProvider()

  def canReloadWorkspace: Boolean =
    capabilities.getCanReload()

  def supportsLanguage(id: String): Boolean =
    Option(capabilities.getCompileProvider())
      .exists(_.getLanguageIds().contains(id)) ||
      Option(capabilities.getDebugProvider())
        .exists(_.getLanguageIds().contains(id)) ||
      Option(capabilities.getRunProvider())
        .exists(_.getLanguageIds().contains(id)) ||
      Option(capabilities.getTestProvider())
        .exists(_.getLanguageIds().contains(id))

  def supportsScala: Boolean = supportsLanguage("scala")

  def supportsJava: Boolean = supportsLanguage("java")

  def isDebuggingProvider: Boolean =
    Option(capabilities.getDebugProvider())
      .exists(_.getLanguageIds().contains("scala"))

  def isJvmEnvironmentSupported: Boolean =
    capabilities.getJvmRunEnvironmentProvider()

  def isDependencySourcesSupported: Boolean =
    capabilities.getDependencySourcesProvider()

  def isDependencyModulesSupported: Boolean =
    capabilities.getDependencyModulesProvider()

  def supportsSyncMethod: Boolean =
    initialConnection.syncModes.isDefined

  def syncModes: Option[List[SyncMode]] =
    initialConnection.syncModes

  /* Currently only Bloop and sbt support running single test cases
   * and ScalaCLI uses Bloop underneath.
   */
  def supportsTestSelection: Boolean =
    isBloop || isSbt || isScalaCLI || isBazel || isMbt

  /* Some users may still use an old version of Bloop that relies on scala-debug-adapter 1.x.
   * Metals does not support scala-debug-adapter 1.x anymore.
   */
  def usesScalaDebugAdapter2x: Boolean = {
    def supportNewDebugAdapter = SemVer.isCompatibleVersion(
      "1.4.10",
      version,
    )
    !isBloop || (isBloop && supportNewDebugAdapter)
  }

  def workspaceDirectory: AbsolutePath = workspace

  def onReconnection(
      index: BuildServerConnection => Future[Unit]
  ): Unit = {
    onReconnection.set(index)
  }

  /**
   * Run build/shutdown procedure
   */
  def shutdown(): Future[Unit] =
    connection.map { conn =>
      try {
        if (isShuttingDown.compareAndSet(false, true)) {
          conn.server.buildShutdown().get(2, TimeUnit.SECONDS)
          conn.server.onBuildExit()
          conn.optLivenessMonitor.foreach(_.shutdown())
          logInfoInProdDebugInTests("Shut down connection with build server.")
          // Cancel pending compilations on our side, this is not needed for Bloop.
          cancel()
        }
      } catch {
        case _: TimeoutException =>
          scribe.error(
            s"timeout: build server '${conn.displayName}' during shutdown"
          )
        case InterruptException() =>
        case e: Throwable =>
          scribe.error(
            s"build shutdown: ${conn.displayName}",
            e,
          )
      }
    }

  def compile(
      params: CompileParams,
      timeout: Option[Timeout],
  ): CompletableFuture[CompileResult] = {
    register(
      server => server.buildTargetCompile(params),
      onFail = Some(
        (
          new CompileResult(StatusCode.CANCELLED),
          s"Cancelling compilation on ${name} server",
        )
      ),
      timeout = timeout,
    )
  }

  def sendStdin(params: ReadParams): Unit = {
    connection.foreach(_.server.onRunReadStdin(params))
  }

  def clean(params: CleanCacheParams): CompletableFuture[CleanCacheResult] = {
    register(server => server.buildTargetCleanCache(params))
  }

  def workspaceReload(): Future[Object] = {
    if (initialConnection.capabilities.getCanReload()) {
      register(server => server.workspaceReload()).asScala
    } else {
      scribe.warn(
        s"${initialConnection.displayName} does not support `workspace/reload`, unable to reload"
      )
      Future.successful(null)
    }
  }

  def mainClasses(
      params: ScalaMainClassesParams,
      retry: Int = 3,
  ): Future[ScalaMainClassesResult] = {
    val resultOnUnsupported = new ScalaMainClassesResult(Collections.emptyList)
    if (supportsScala) {
      val onFail = Some(
        (
          resultOnUnsupported,
          "Scala main classes not supported by server",
        )
      )
      register(
        // Metals doesn't use buildTarget/jvmRunEnvironment for main class discovery yet
        server =>
          server.buildTargetScalaMainClasses(params): @nowarn(
            "cat=deprecation"
          ),
        onFail,
        timeout(1),
        restartByDefault = true,
      ).asScala.recoverWith {
        case _: TimeoutException if retry > 0 => mainClasses(params, retry - 1)
      }
    } else Future.successful(resultOnUnsupported)

  }

  def testClasses(
      params: ScalaTestClassesParams,
      retry: Int = 3,
  ): Future[ScalaTestClassesResult] = {
    val resultOnUnsupported = new ScalaTestClassesResult(Collections.emptyList)
    if (supportsScala) {
      val onFail = Some(
        (
          resultOnUnsupported,
          "Scala test classes not supported by server",
        )
      )
      register(
        // BSP has no non-deprecated request that lists test classes
        server =>
          server.buildTargetScalaTestClasses(params): @nowarn(
            "cat=deprecation"
          ),
        onFail,
        timeout(1),
        restartByDefault = true,
      ).asScala.recoverWith {
        case _: TimeoutException if retry > 0 => testClasses(params, retry - 1)
      }
    } else Future.successful(resultOnUnsupported)
  }

  def startDebugSession(
      params: DebugSessionParams,
      cancelPromise: Promise[Unit],
  ): Future[URI] = {
    val completableFuture = register(server => server.debugSessionStart(params))
    cancelPromise.future.foreach(_ => completableFuture.cancel(true))
    completableFuture.asScala.map(address => URI.create(address.getUri))
  }

  private def jvmRunEnvironment[Env: ClassTag](
      isProvider: BuildServerConnection.LauncherConnection => Boolean,
      getEnv: MetalsBuildServer => CompletableFuture[Env],
      bspTargetName: String,
      empty: => Env,
  ): Future[Env] = {
    connection.flatMap { conn =>
      if (isProvider(conn)) {
        register(
          server => getEnv(server),
          onFail = Some(
            (
              empty,
              s"${name} should support `$bspTargetName`, but it fails.",
            )
          ),
        ).asScala
      } else {
        LogOnce.warn(JvmRunEnvironmentNotSupported(conn.displayName))
        Future.successful(empty)
      }
    }
  }

  def jvmRunEnvironment(
      params: JvmRunEnvironmentParams
  ): Future[JvmRunEnvironmentResult] = {
    jvmRunEnvironment(
      isProvider = _.capabilities.getJvmRunEnvironmentProvider,
      getEnv = _.buildTargetJvmRunEnvironment(params),
      bspTargetName = "buildTarget/jvmRunEnvironment",
      empty = new JvmRunEnvironmentResult(Collections.emptyList),
    )
  }

  def jvmTestEnvironment(
      params: JvmTestEnvironmentParams
  ): Future[JvmTestEnvironmentResult] = {
    jvmRunEnvironment(
      isProvider = _.capabilities.getJvmTestEnvironmentProvider,
      getEnv = _.buildTargetJvmTestEnvironment(params),
      bspTargetName = "buildTarget/jvmTestEnvironment",
      empty = new JvmTestEnvironmentResult(Collections.emptyList),
    )
  }

  def workspaceBuildTargets(): Future[WorkspaceBuildTargetsResult] = {
    register(server => server.workspaceBuildTargets()).asScala
  }

  def buildTargetJavacOptions(
      params: JavacOptionsParams
  ): Future[JavacOptionsResult] = {
    val resultOnJavacOptionsUnsupported = new JavacOptionsResult(
      List.empty[JavacOptionsItem].asJava
    )
    if (isSbt) Future.successful(resultOnJavacOptionsUnsupported)
    else {
      if (supportsJava) {
        val onFail = Some(
          (
            resultOnJavacOptionsUnsupported,
            "Java targets not supported by server",
          )
        )
        register(
          server => server.buildTargetJavacOptions(params),
          onFail,
        ).asScala
      } else Future.successful(resultOnJavacOptionsUnsupported)
    }
  }

  def buildTargetRun(
      params: RunParams,
      cancelPromise: Promise[Unit],
  ): Future[RunResult] = {
    val completableFuture = register(server => server.buildTargetRun(params))
    cancelPromise.future.foreach { _ =>
      completableFuture.cancel(true)
    }
    completableFuture.asScala
  }

  def buildTargetTest(
      params: TestParams,
      cancelPromise: Promise[Unit],
  ): Future[TestResult] = {
    val completableFuture = register(server => server.buildTargetTest(params))
    cancelPromise.future.foreach { _ =>
      completableFuture.cancel(true)
    }
    completableFuture.asScala
  }

  def buildTargetJvmClasspath(
      params: JvmCompileClasspathParams,
      cancelPromise: Promise[Unit],
  ): Future[JvmCompileClasspathResult] = {
    val resultOnScalaOptionsUnsupported = new JvmCompileClasspathResult(
      List.empty[JvmCompileClasspathItem].asJava
    )
    if (supportsLazyClasspathResolution) {
      val onFail =
        Some(
          (
            resultOnScalaOptionsUnsupported,
            "Jvm compile classpath request not supported by server",
          )
        )
      val completable = register(
        server => server.buildTargetJvmCompileClasspath(params),
        onFail,
      )
      cancelPromise.future.map(_ => completable.cancel(true))
      val description = if (params.getTargets().size() == 1) {
        params.getTargets().get(0).getUri()
      } else {
        s"${params.getTargets().size()} targets"
      }
      progress.trackFuture(
        s"Resolving classpath for $description",
        completable.asScala,
      )
    } else Future.successful(resultOnScalaOptionsUnsupported)
  }

  def buildTargetScalacOptions(
      params: ScalacOptionsParams
  ): Future[ScalacOptionsResult] = {
    val resultOnScalaOptionsUnsupported = new ScalacOptionsResult(
      List.empty[ScalacOptionsItem].asJava
    )
    if (supportsScala) {
      val onFail = Some(
        (
          resultOnScalaOptionsUnsupported,
          "Scala targets not supported by server",
        )
      )
      register(
        server => server.buildTargetScalacOptions(params),
        onFail,
      ).asScala
    } else Future.successful(resultOnScalaOptionsUnsupported)
  }

  def buildTargetSources(params: SourcesParams): Future[SourcesResult] = {
    register(server => server.buildTargetSources(params)).asScala
  }

  def buildTargetDependencySources(
      params: DependencySourcesParams
  ): Future[DependencySourcesResult] = {
    if (isDependencySourcesSupported) {
      register(server => server.buildTargetDependencySources(params)).asScala
    } else {
      scribe.warn(
        s"${initialConnection.displayName} does not support `buildTarget/dependencySources`, unable to fetch dependency sources."
      )
      val empty = new DependencySourcesResult(Collections.emptyList)
      Future.successful(empty)
    }
  }

  def buildTargetInverseSources(
      params: InverseSourcesParams
  ): Future[InverseSourcesResult] = {
    if (initialConnection.capabilities.getInverseSourcesProvider()) {
      register(server => server.buildTargetInverseSources(params)).asScala
    } else {
      scribe.warn(
        s"${initialConnection.displayName} does not support `buildTarget/inverseSources`, unable to fetch targets owning source."
      )
      val empty = new InverseSourcesResult(Collections.emptyList)
      Future.successful(empty)
    }
  }

  def buildTargetWrappedSources(
      params: WrappedSourcesParams
  ): Future[WrappedSourcesResult] = {
    if (supportsWrappedSources)
      // this calls https://github.com/VirtusLab/scala-cli/blob/6efbefb1d864c0ee36156f9ac8489d0e14ee54c4/modules/scala-cli-bsp/src/main/java/scala/build/bsp/ScalaScriptBuildServer.java#L7-L12
      register(server => server.buildTargetWrappedSources(params)).asScala
    else
      Future.successful(
        new WrappedSourcesResult(List.empty[WrappedSourcesItem].asJava)
      )
  }

  def buildTargetDependencyModules(
      params: DependencyModulesParams
  ): Future[DependencyModulesResult] = {
    if (isDependencyModulesSupported)
      register(server => server.buildTargetDependencyModules(params)).asScala
    else
      Future.successful(
        new DependencyModulesResult(List.empty[DependencyModulesItem].asJava)
      )
  }

  def workspaceSync(
      params: WorkspaceSyncParams
  ): Future[WorkspaceSyncResult] = {
    if (supportsSyncMethod)
      register(server => server.workspaceSync(params)).asScala
    else
      Future.successful(new WorkspaceSyncResult(Collections.emptyList()))
  }

  private val cancelled = new AtomicBoolean(false)

  initialConnection.setReconnect(() => reconnect().ignoreValue)

  override def cancel(): Unit = {
    if (cancelled.compareAndSet(false, true)) {
      requestRegistry.cancel()
    }
  }

  private def askUser(
      original: Future[BuildServerConnection.LauncherConnection]
  ): Future[BuildServerConnection.LauncherConnection] = {
    if (config.askToReconnect) {
      if (!reconnectNotification.isDismissed) {
        val params = Messages.DisconnectedServer.params()
        languageClient
          .showMessageRequest(
            params,
            ConnectionProvider.ConnectRequestCancelationGroup,
          )
          .flatMap {
            case response
                if response == Messages.DisconnectedServer.reconnect =>
              reestablishConnection(original)
            case response if response == Messages.DisconnectedServer.notNow =>
              reconnectNotification.dismiss(5, TimeUnit.MINUTES)
              connection
            case _ =>
              connection
          }
      } else {
        connection
      }
    } else {
      reestablishConnection(original)
    }
  }

  private def reconnect(): Future[BuildServerConnection.LauncherConnection] = {
    val original = connection
    if (!isShuttingDown.get()) {
      synchronized {
        // if the future is different then the connection is already being reestablished
        if (connection eq original) {
          connection = askUser(original).map { conn =>
            // version can change when reconnecting
            _version.set(conn.version)
            requestRegistry.addOngoingRequest(conn.cancelables)
            conn.setReconnect(() => reconnect().ignoreValue)
            conn
          }
          connection.foreach(_ => onReconnection.get()(this))
        }
        connection
      }
    } else {
      connection
    }

  }

  private def register[T: ClassTag](
      action: MetalsBuildServer => CompletableFuture[T],
      onFail: => Option[(T, String)] = None,
      timeout: Option[Timeout] = None,
      restartByDefault: Boolean = false,
  ): CompletableFuture[T] = {
    val localCancelable = new MutableCancelable()
    def runWithCanceling(
        launcherConnection: BuildServerConnection.LauncherConnection
    ): Future[T] = {
      val CancelableFuture(result, cancelable) = requestRegistry.register(
        action = () => action(launcherConnection.server),
        timeout = timeout,
        cancelByDefault = restartByDefault,
      )
      localCancelable.add(cancelable)
      result.onComplete(_ => localCancelable.remove(cancelable))
      result
    }

    val original = connection
    val actionFuture = original
      .flatMap { launcherConnection =>
        runWithCanceling(launcherConnection)
      }
      .recoverWith {
        case io: JsonRpcException if io.getCause.isInstanceOf[IOException] =>
          synchronized {
            reconnect().flatMap(conn => runWithCanceling(conn))
          }
        // Don't use the `onFail` result, it would hide that the data is missing.
        case OutOfMemory(oom) =>
          val name = summon[ClassTag[T]].runtimeClass.getSimpleName
          scribe.warn(s"Ran out of memory in the attempt to get: $name")
          Future.failed(oom)
        case t if summon[ClassTag[T]].runtimeClass.getSimpleName != "Object" =>
          val name = summon[ClassTag[T]].runtimeClass.getSimpleName
          val message = onFail
            .map { (_, msg) => msg }
            .getOrElse(s"Failed to run request with params ${name}")

          t match {
            case _: CancellationException =>
              scribe.info(message)
            case issue: MessageIssueException =>
              scribe.info(issue.getRpcMessage().toString())
            case _ =>
              scribe.info(message, t)
          }
          onFail
            .map { (defaultResult, _) =>
              Future.successful(defaultResult)
            }
            .getOrElse({
              Future.failed(new MetalsBspException(name, t))
            })
      }

    CancelTokens.future { token =>
      token.onCancel().asScala.onComplete {
        case Success(java.lang.Boolean.TRUE) => localCancelable.cancel()
        case _ =>
      }
      actionFuture
    }
  }

}

object BuildServerConnection {

  final case class BspExtraBuildParams(
      javaSemanticdbVersion: String,
      semanticdbVersion: String,
      supportedScalaVersions: java.util.List[String],
      enableBestEffortMode: Boolean,
      javaSemanticdbOrganization: String,
  )

  final case class InitializeBuildData(
      enabledRules: Array[String]
  )

  private[metals] case class LauncherConnection(
      transport: BuildServerTransport,
      server: MetalsBuildServer,
      displayName: String,
      cancelServer: Cancelable,
      version: String,
      capabilities: BuildServerCapabilities,
      optLivenessMonitor: Option[ServerLivenessMonitor],
      syncModes: Option[List[SyncMode]],
  ) {

    def cancelables: List[Cancelable] =
      cancelServer :: transport.cancelables

    def setReconnect(
        reconnect: () => Future[Unit]
    )(using ExecutionContext): Unit =
      transport.finishedPromise.future.foreach(_ => reconnect())

    /**
     * Whether we can call buildTargetWrappedSources through the BSP connection.
     *
     * As much as possible, we try to call buildTargetWrappedSources through BSP only when we know
     * the build server supports it. Theoretically, we could try to call it, and catch the JSONRPC
     * error saying that endpoint isn't supported, but some build servers (sbt) don't respond
     * with an error in such a case, but rather… don't answer, and let the client timeout. Which
     * makes sbt BSP support unusable here.
     * We could also add a dedicated field for it in BuildServerCapabilities, but that requires
     * updating the build server protocol itself, which I'd rather avoid at this point, as this
     * feature is somewhat experimental.
     * The only "dynamic" way I could find to advertize that capability is via a language ids
     * field, so that's what we use here, with that "scala-sc" language.
     */
    def supportsWrappedSources: Boolean =
      Option(capabilities.getCompileProvider())
        .exists(_.getLanguageIds().contains("scala-sc"))
  }
}

/**
 * How Metals talks to a build server.
 */
sealed trait BuildServerTransport {
  def serverName: String
  def cancelables: List[Cancelable]
  def finishedPromise: Promise[Unit]
}

/**
 * A build server reached through JSON-RPC over a pair of streams.
 */
case class SocketConnection(
    serverName: String,
    output: ClosableOutputStream,
    input: InputStream,
    cancelables: List[Cancelable],
    finishedPromise: Promise[Unit],
) extends BuildServerTransport

/**
 * A build server running in the Metals process, called without JSON-RPC
 * serialization, see [[InProcessEndpoint]].
 *
 * @param server proxy to the build server, already connected to the client
 */
case class InProcessConnection(
    serverName: String,
    server: MetalsBuildServer,
    cancelables: List[Cancelable],
    finishedPromise: Promise[Unit],
) extends BuildServerTransport
