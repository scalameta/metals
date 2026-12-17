package tests

import java.io.IOException
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

import scala.concurrent.ExecutionContext
import scala.concurrent.ExecutionContextExecutorService
import scala.concurrent.Future
import scala.concurrent.Promise

import scala.meta.internal.metals.BloopServers
import scala.meta.internal.metals.BuildServerConnection
import scala.meta.internal.metals.BuildServerConnection.RecoverConnectAction
import scala.meta.internal.metals.Cancelable
import scala.meta.internal.metals.ClientConfiguration
import scala.meta.internal.metals.ClosableOutputStream
import scala.meta.internal.metals.DismissedNotifications
import scala.meta.internal.metals.Messages
import scala.meta.internal.metals.MetalsBuildClient
import scala.meta.internal.metals.MetalsServerConfig
import scala.meta.internal.metals.SocketConnection
import scala.meta.internal.metals.Time
import scala.meta.internal.metals.UserConfiguration
import scala.meta.internal.metals.WorkDoneProgress
import scala.meta.internal.metals.clients.language.ConfiguredLanguageClient
import scala.meta.internal.metals.clients.language.DelegatingLanguageClient
import scala.meta.internal.metals.clients.language.NoopLanguageClient
import scala.meta.io.AbsolutePath

import ch.epfl.scala.{bsp4j => b}
import org.eclipse.lsp4j.jsonrpc.JsonRpcException
import org.eclipse.lsp4j.jsonrpc.Launcher
import org.eclipse.lsp4j.jsonrpc.services.JsonNotification
import org.eclipse.lsp4j.jsonrpc.services.JsonRequest
import org.eclipse.{lsp4j => l}

/**
 * Unit tests for the wedged-build-server recovery in
 * `BuildServerConnection.fromSockets` and `BloopServers` (see issue #3146):
 * the decision that restarts the server once on the first connection failure
 * (and never more, so we don't thrash), and the stop-and-wait helper that must
 * never hang recovery, no matter how the server misbehaves.
 */
class BuildServerConnectionRecoverySuite extends BaseSuite {

  // A real thread pool, not `munitExecutionContext`: the latter runs `Future`
  // bodies inline on the test thread, which would deadlock the tests below
  // that block inside a `Future` until the code under test unblocks them.
  implicit val ec: ExecutionContextExecutorService =
    ExecutionContext.fromExecutorService(Executors.newCachedThreadPool())
  private val scheduler = Executors.newSingleThreadScheduledExecutor()

  override def afterAll(): Unit = {
    scheduler.shutdownNow()
    ec.shutdownNow()
    Thread.interrupted()
    super.afterAll()
  }

  test("stop-wedged-server-stops") {
    // The healthy path: exit brings the server down, the wait observes it.
    val running = new AtomicBoolean(true)
    BloopServers
      .stopWedgedServer(
        exitServer = () => running.set(false),
        isServerRunning = () => running.get(),
        scheduler,
        timeoutMs = 5000,
      )
      .map(_ => assert(!running.get()))
  }

  test("stop-wedged-server-hanging-exit") {
    // A truly hung server can block `ng-stop` forever; recovery must still
    // complete once the timeout passes.
    val hangForever = new CountDownLatch(1)
    BloopServers
      .stopWedgedServer(
        exitServer = () => hangForever.await(),
        isServerRunning = () => true,
        scheduler,
        timeoutMs = 200,
      )
      .map(_ => ())
  }

  test("stop-wedged-server-broken-check") {
    // A failing liveness check must complete recovery, not hang it.
    val checks = new AtomicBoolean(false)
    BloopServers
      .stopWedgedServer(
        exitServer = () => (),
        isServerRunning = () => {
          checks.set(true)
          throw new IOException("daemon socket gone")
        },
        scheduler,
        timeoutMs = 5000,
      )
      .map(_ => assert(checks.get()))
  }

  test("stop-wedged-server-stops-eventually") {
    // The server takes a few polls to go down after exit; the wait keeps
    // polling instead of giving up on the first still-running check.
    val running = new AtomicBoolean(true)
    val exited = new CountDownLatch(1)
    Future {
      exited.await()
      Thread.sleep(300)
      running.set(false)
    }
    BloopServers
      .stopWedgedServer(
        exitServer = () => exited.countDown(),
        isServerRunning = () => running.get(),
        scheduler,
        timeoutMs = 5000,
      )
      .map(_ => assert(!running.get()))
  }

  test("first-failure-recovers") {
    // The first timeout or IO failure triggers a one-shot recovery of a
    // possibly-wedged server before retrying.
    assertEquals(
      RecoverConnectAction(
        new TimeoutException(),
        retriesLeft = 5,
        alreadyRecovered = false,
      ),
      RecoverConnectAction.RecoverAndRetry,
    )
    assertEquals(
      RecoverConnectAction(
        new IOException(),
        retriesLeft = 5,
        alreadyRecovered = false,
      ),
      RecoverConnectAction.RecoverAndRetry,
    )
  }

  test("recovery-is-one-shot") {
    // Once recovery has been spent, timeouts fall back to a plain retry and the
    // server is never restarted again.
    assertEquals(
      RecoverConnectAction(
        new TimeoutException(),
        retriesLeft = 4,
        alreadyRecovered = true,
      ),
      RecoverConnectAction.Retry,
    )
    // An IO failure after recovery means the fresh server is unreachable too, so
    // we stop rather than retry.
    assertEquals(
      RecoverConnectAction(
        new IOException(),
        retriesLeft = 4,
        alreadyRecovered = true,
      ),
      RecoverConnectAction.GiveUp,
    )
  }

  test("give-up-when-retries-exhausted") {
    assertEquals(
      RecoverConnectAction(
        new TimeoutException(),
        retriesLeft = 0,
        alreadyRecovered = false,
      ),
      RecoverConnectAction.GiveUp,
    )
    assertEquals(
      RecoverConnectAction(
        new TimeoutException(),
        retriesLeft = 0,
        alreadyRecovered = true,
      ),
      RecoverConnectAction.GiveUp,
    )
  }

  test("give-up-on-unrelated-errors") {
    // Errors that aren't connection timeouts/IO failures propagate unchanged.
    assertEquals(
      RecoverConnectAction(
        new RuntimeException("boom"),
        retriesLeft = 5,
        alreadyRecovered = false,
      ),
      RecoverConnectAction.GiveUp,
    )
  }

  test("wrapped-errors-trigger-recovery") {
    val brokenPipe = new ExecutionException(
      new JsonRpcException(new IOException("Broken pipe"))
    )
    assertEquals(
      RecoverConnectAction(
        brokenPipe,
        retriesLeft = 5,
        alreadyRecovered = false,
      ),
      RecoverConnectAction.RecoverAndRetry,
    )
    assertEquals(
      RecoverConnectAction(
        brokenPipe,
        retriesLeft = 4,
        alreadyRecovered = true,
      ),
      RecoverConnectAction.GiveUp,
    )
    val wrappedTimeout = new CompletionException(new TimeoutException())
    assertEquals(
      RecoverConnectAction(
        wrappedTimeout,
        retriesLeft = 5,
        alreadyRecovered = false,
      ),
      RecoverConnectAction.RecoverAndRetry,
    )
    assertEquals(
      RecoverConnectAction(
        wrappedTimeout,
        retriesLeft = 4,
        alreadyRecovered = true,
      ),
      RecoverConnectAction.Retry,
    )
    assertEquals(
      RecoverConnectAction(
        new ExecutionException(new RuntimeException("boom")),
        retriesLeft = 5,
        alreadyRecovered = false,
      ),
      RecoverConnectAction.GiveUp,
    )
  }

  test("initialize-failure-cancels-socket") {
    val workspace = AbsolutePath(
      Files.createTempDirectory("metals-bsp-init-fail")
    )
    val socketCancelled = new AtomicBoolean(false)
    val closedOut = new PipedOutputStream()
    val closedIn = new PipedInputStream(closedOut)
    closedIn.close()

    val connFuture = BuildServerConnection.fromSockets(
      projectRoot = workspace,
      bspTraceRoot = workspace,
      localClient = noopBuildClient,
      languageClient = noopConfiguredClient,
      connect = () =>
        Future.successful(
          SocketConnection(
            serverName = "test-bsp",
            output = new ClosableOutputStream(closedOut, "test-out"),
            input = closedIn,
            cancelables = List(Cancelable(() => socketCancelled.set(true))),
            finishedPromise = Promise[Unit](),
          )
        ),
      requestTimeOutNotification = null,
      reconnectNotification = null,
      config = MetalsServerConfig.default.copy(askToReconnect = false),
      userConfiguration = UserConfiguration(),
      serverName = "test-bsp",
      retry = 0,
      workDoneProgress = new WorkDoneProgress(NoopLanguageClient, Time.system),
    )

    connFuture
      .transform(attempt => scala.util.Success(attempt))
      .map { attempt =>
        assert(attempt.isFailure, s"Expected failure, got $attempt")
        assert(
          socketCancelled.get(),
          "Expected socket cancelables to be cancelled on initialize failure",
        )
      }
  }

  test("recovers-after-failed-reconnect") {
    val workspace = AbsolutePath(
      Files.createTempDirectory("metals-bsp-reconnect")
    )
    val attempt = new AtomicInteger(0)
    var firstServerClose: () => Unit = () => ()
    var secondServerClose: () => Unit = () => ()

    val connect: () => Future[SocketConnection] = () => {
      attempt.incrementAndGet() match {
        case 1 =>
          val (socket, close) = createFakeSocket("1.0")
          firstServerClose = close
          Future.successful(socket)
        case 2 =>
          Future.failed(new IOException("temporary outage during reconnect"))
        case _ =>
          val (socket, close) = createFakeSocket("2.0")
          secondServerClose = close
          Future.successful(socket)
      }
    }

    for {
      conn <- BuildServerConnection.fromSockets(
        projectRoot = workspace,
        bspTraceRoot = workspace,
        localClient = noopBuildClient,
        languageClient = noopConfiguredClient,
        connect = connect,
        requestTimeOutNotification = null,
        reconnectNotification = null,
        config = MetalsServerConfig.default.copy(askToReconnect = false),
        userConfiguration = UserConfiguration(),
        serverName = "test-bsp",
        retry = 0,
        workDoneProgress = new WorkDoneProgress(NoopLanguageClient, Time.system),
      )
      targets1 <- conn.workspaceBuildTargets()
      _ = assertEquals(targets1.getTargets().size(), 0)
      _ = assertEquals(conn.version, "1.0")
      // Drop the first server so the next request triggers reconnect (attempt 2),
      // which fails and leaves `connection` as a failed Future.
      _ = firstServerClose()
      failedAttempt <- conn
        .workspaceBuildTargets()
        .transform(t => scala.util.Success(t))
      _ = assert(
        failedAttempt.isFailure,
        s"Expected request to fail during temporary outage, got $failedAttempt",
      )
      // Next request must recover from the failed connection Future (attempt 3)
      // instead of staying permanently poisoned.
      targets2 <- conn.workspaceBuildTargets()
      _ = assertEquals(targets2.getTargets().size(), 0)
      _ = assertEquals(conn.version, "2.0")
      _ <- conn.shutdown()
      _ = secondServerClose()
    } yield ()
  }

  test("declined-reconnect-prompt-does-not-hang") {
    val workspace = AbsolutePath(
      Files.createTempDirectory("metals-bsp-decline-reconnect")
    )
    val attempt = new AtomicInteger(0)
    var firstServerClose: () => Unit = () => ()
    val promptResponse =
      new AtomicReference[l.MessageActionItem](
        Messages.DisconnectedServer.reconnect
      )
    val promptCount = new AtomicInteger(0)
    val dismissed = new AtomicBoolean(false)
    val notifications = new DismissedNotifications(
      () => throw new UnsupportedOperationException,
      Time.system,
    )
    val reconnectNotification = new notifications.Notification(0) {
      override def isDismissed: Boolean = dismissed.get()
      override def dismiss(count: Long, unit: TimeUnit): Unit =
        dismissed.set(true)
    }
    val respondingClient = new ConfiguredLanguageClient(
      new DelegatingLanguageClient(NoopLanguageClient) {
        override def showMessageRequest(
            params: l.ShowMessageRequestParams
        ): CompletableFuture[l.MessageActionItem] = {
          promptCount.incrementAndGet()
          // Complete asynchronously so `connection = askUser(expected).map(...)`
          // has already been assigned when `askUser`'s `flatMap` runs.
          CompletableFuture.supplyAsync(
            () => {
              Thread.sleep(20)
              promptResponse.get()
            },
            ec,
          )
        }
      },
      ClientConfiguration.default,
      None,
    )

    val connect: () => Future[SocketConnection] = () => {
      attempt.incrementAndGet() match {
        case 1 =>
          val (socket, close) = createFakeSocket("1.0")
          firstServerClose = close
          Future.successful(socket)
        case _ =>
          Future.failed(new IOException("server unavailable"))
      }
    }

    for {
      conn <- BuildServerConnection.fromSockets(
        projectRoot = workspace,
        bspTraceRoot = workspace,
        localClient = noopBuildClient,
        languageClient = respondingClient,
        connect = connect,
        requestTimeOutNotification = reconnectNotification,
        reconnectNotification = reconnectNotification,
        config = MetalsServerConfig.default.copy(askToReconnect = true),
        userConfiguration = UserConfiguration(),
        serverName = "test-bsp",
        retry = 0,
        workDoneProgress = new WorkDoneProgress(NoopLanguageClient, Time.system),
      )
      // Drop the first server and accept reconnect -> fails, leaving `connection` failed.
      _ = firstServerClose()
      res1 <- conn.workspaceBuildTargets().transform(scala.util.Success(_))
      _ = assert(res1.isFailure)
      _ = assertEquals(promptCount.get(), 1)
      // Default-response branch (prompt dismissed with null) must not hang.
      _ = promptResponse.set(null)
      res2 <- conn.workspaceBuildTargets().transform(scala.util.Success(_))
      _ = assert(res2.isFailure)
      _ = assertEquals(promptCount.get(), 2)
      _ = assert(!dismissed.get())
      // notNow branch must dismiss notification and complete without hanging.
      _ = promptResponse.set(Messages.DisconnectedServer.notNow)
      res3 <- conn.workspaceBuildTargets().transform(scala.util.Success(_))
      _ = assert(res3.isFailure)
      _ = assertEquals(promptCount.get(), 3)
      _ = assert(dismissed.get())
      // Already-dismissed branch must not prompt again and must not hang.
      res4 <- conn.workspaceBuildTargets().transform(scala.util.Success(_))
      _ = assert(res4.isFailure)
      _ = assertEquals(promptCount.get(), 3)
    } yield ()
  }

  test("cancel-while-reconnect-pending-prevents-replacement-dispatch") {
    val workspace = AbsolutePath(
      Files.createTempDirectory("metals-bsp-cancel-reconnect")
    )
    val attempt = new AtomicInteger(0)
    var firstServerClose: () => Unit = () => ()
    var secondServerClose: () => Unit = () => ()
    val reconnectStarted = new CountDownLatch(1)
    val reconnectGate = Promise[SocketConnection]()
    val replacementCompileCalls = new AtomicInteger(0)

    val connect: () => Future[SocketConnection] = () => {
      attempt.incrementAndGet() match {
        case 1 =>
          val (socket, close) = createFakeSocket("1.0")
          firstServerClose = close
          Future.successful(socket)
        case _ =>
          reconnectStarted.countDown()
          reconnectGate.future
      }
    }

    for {
      conn <- BuildServerConnection.fromSockets(
        projectRoot = workspace,
        bspTraceRoot = workspace,
        localClient = noopBuildClient,
        languageClient = noopConfiguredClient,
        connect = connect,
        requestTimeOutNotification = null,
        reconnectNotification = null,
        config = MetalsServerConfig.default.copy(askToReconnect = false),
        userConfiguration = UserConfiguration(),
        serverName = "test-bsp",
        retry = 0,
        workDoneProgress = new WorkDoneProgress(NoopLanguageClient, Time.system),
      )
      // Drop the first server so `compile` hits IOException and blocks on reconnect.
      _ = firstServerClose()
      compileFuture = conn.compile(
        new b.CompileParams(Collections.emptyList()),
        timeout = None,
      )
      _ = assert(
        reconnectStarted.await(5, TimeUnit.SECONDS),
        "Expected reconnect to start after broken pipe",
      )
      // Cancel while reconnect is still pending so `localCancelable` drains
      // before the replacement server is ready.
      _ = assert(compileFuture.cancel(true))
      _ = Thread.sleep(50)
      (socket2, close2) = createFakeSocket(
        "2.0",
        onCompile = () => {
          replacementCompileCalls.incrementAndGet()
          ()
        },
      )
      _ = secondServerClose = close2
      _ = reconnectGate.success(socket2)
      // Verify the reconnected server is healthy and the cancelled compile was not dispatched.
      targets <- conn.workspaceBuildTargets()
      _ = assertEquals(targets.getTargets().size(), 0)
      _ = assertEquals(conn.version, "2.0")
      _ = assertEquals(replacementCompileCalls.get(), 0)
      _ <- conn.shutdown()
      _ = secondServerClose()
    } yield ()
  }

  test("obsolete-socket-completion-does-not-trigger-reconnect") {
    val workspace = AbsolutePath(
      Files.createTempDirectory("metals-bsp-obsolete-socket")
    )
    val attempt = new AtomicInteger(0)
    val disconnectCount = new AtomicInteger(0)
    val finished1 = Promise[Unit]()
    val finished2 = Promise[Unit]()
    var firstServerClose: () => Unit = () => ()
    var secondServerClose: () => Unit = () => ()
    var thirdServerClose: () => Unit = () => ()
    val reconnectedToV2 = new CountDownLatch(1)
    val reconnectedToV3 = new CountDownLatch(1)

    val spyingBuildClient = new MetalsBuildClient {
      override def onBuildShowMessage(params: l.MessageParams): Unit = ()
      override def onBuildLogMessage(params: l.MessageParams): Unit = ()
      override def onBuildPublishDiagnostics(
          params: b.PublishDiagnosticsParams
      ): Unit = ()
      override def onBuildTargetDidChange(
          params: b.DidChangeBuildTarget
      ): Unit = ()
      override def onBuildTargetCompileReport(params: b.CompileReport): Unit =
        ()
      override def buildHasErrors(
          buildTargetId: b.BuildTargetIdentifier
      ): Boolean = false
      override def buildHasErrors(file: AbsolutePath): Boolean = false
      override def buildHasErrors: Boolean = false
      override def onBuildServerDisconnect(
          connection: BuildServerConnection
      ): Unit = {
        val _ = connection
        disconnectCount.incrementAndGet()
        ()
      }
    }

    val connect: () => Future[SocketConnection] = () => {
      attempt.incrementAndGet() match {
        case 1 =>
          val (socket, close) =
            createFakeSocket("1.0", finishedPromise = finished1)
          firstServerClose = close
          Future.successful(socket)
        case 2 =>
          val (socket, close) =
            createFakeSocket("2.0", finishedPromise = finished2)
          secondServerClose = close
          Future.successful(socket)
        case _ =>
          val (socket, close) = createFakeSocket("3.0")
          thirdServerClose = close
          Future.successful(socket)
      }
    }

    for {
      conn <- BuildServerConnection.fromSockets(
        projectRoot = workspace,
        bspTraceRoot = workspace,
        localClient = spyingBuildClient,
        languageClient = noopConfiguredClient,
        connect = connect,
        requestTimeOutNotification = null,
        reconnectNotification = null,
        config = MetalsServerConfig.default.copy(askToReconnect = false),
        userConfiguration = UserConfiguration(),
        serverName = "test-bsp",
        retry = 0,
        workDoneProgress = new WorkDoneProgress(NoopLanguageClient, Time.system),
      )
      _ = conn.onReconnection { c =>
        if (c.version == "2.0") reconnectedToV2.countDown()
        else if (c.version == "3.0") reconnectedToV3.countDown()
        Future.unit
      }
      // Drop the first server so a request triggers reconnect to v2.
      _ = firstServerClose()
      _ <- conn.workspaceBuildTargets()
      _ = assert(
        reconnectedToV2.await(5, TimeUnit.SECONDS),
        "Expected reconnect callback for v2",
      )
      _ = assertEquals(conn.version, "2.0")
      _ = assertEquals(attempt.get(), 2)
      _ = assertEquals(disconnectCount.get(), 1)
      // Complete the obsolete v1 socket's finishedPromise after v2 is active:
      // must NOT trigger reconnect or progress cleanup.
      _ = finished1.trySuccess(())
      _ = Thread.sleep(50)
      _ <- conn.workspaceBuildTargets()
      _ = assertEquals(conn.version, "2.0")
      _ = assertEquals(attempt.get(), 2)
      _ = assertEquals(disconnectCount.get(), 1)
      // Complete the active v2 socket's finishedPromise:
      // MUST trigger progress cleanup and reconnect to v3.
      _ = finished2.trySuccess(())
      _ = assert(
        reconnectedToV3.await(5, TimeUnit.SECONDS),
        "Expected reconnect to v3 when active v2 socket completed",
      )
      _ = assertEquals(conn.version, "3.0")
      _ = assertEquals(attempt.get(), 3)
      _ = assertEquals(disconnectCount.get(), 2)
      _ <- conn.shutdown()
      _ = secondServerClose()
      _ = thirdServerClose()
    } yield ()
  }

  private def createFakeSocket(
      version: String,
      onCompile: () => Unit = () => (),
      finishedPromise: Promise[Unit] = Promise[Unit](),
  ): (SocketConnection, () => Unit) = {
    val clientToServerOut = new PipedOutputStream()
    val clientToServerIn = new PipedInputStream(clientToServerOut)
    val serverToClientOut = new PipedOutputStream()
    val serverToClientIn = new PipedInputStream(serverToClientOut)

    val fakeServer = new FakeBspServer(version, onCompile)
    val serverLauncher = new Launcher.Builder[MetalsBuildClient]()
      .setLocalService(fakeServer)
      .setRemoteInterface(classOf[MetalsBuildClient])
      .setInput(clientToServerIn)
      .setOutput(serverToClientOut)
      .setExecutorService(ec)
      .create()
    val listening = serverLauncher.startListening()

    val closeServer: () => Unit = () => {
      listening.cancel(true)
      clientToServerIn.close()
      serverToClientOut.close()
    }

    val socket = SocketConnection(
      serverName = "test-bsp",
      output = new ClosableOutputStream(clientToServerOut, s"out-$version"),
      input = serverToClientIn,
      cancelables = List(
        Cancelable { () =>
          closeServer()
          clientToServerOut.close()
          serverToClientIn.close()
        }
      ),
      finishedPromise = finishedPromise,
    )
    (socket, closeServer)
  }

  private def noopConfiguredClient = new ConfiguredLanguageClient(
    NoopLanguageClient,
    ClientConfiguration.default,
    None,
  )

  private val noopBuildClient: MetalsBuildClient = new MetalsBuildClient {
    override def onBuildShowMessage(params: l.MessageParams): Unit = ()
    override def onBuildLogMessage(params: l.MessageParams): Unit = ()
    override def onBuildPublishDiagnostics(
        params: b.PublishDiagnosticsParams
    ): Unit = ()
    override def onBuildTargetDidChange(
        params: b.DidChangeBuildTarget
    ): Unit = ()
    override def onBuildTargetCompileReport(params: b.CompileReport): Unit = ()
    override def buildHasErrors(
        buildTargetId: b.BuildTargetIdentifier
    ): Boolean = false
    override def buildHasErrors(file: AbsolutePath): Boolean = false
    override def buildHasErrors: Boolean = false
  }

  private class FakeBspServer(version: String, onCompile: () => Unit) {
    @JsonRequest("build/initialize")
    def buildInitialize(
        params: b.InitializeBuildParams
    ): CompletableFuture[b.InitializeBuildResult] = {
      val _ = params
      val capabilities = new b.BuildServerCapabilities()
      capabilities.setCompileProvider(
        new b.CompileProvider(Collections.singletonList("scala"))
      )
      CompletableFuture.completedFuture(
        new b.InitializeBuildResult("test-bsp", version, "2.0.0", capabilities)
      )
    }

    @JsonNotification("build/initialized")
    def onBuildInitialized(): Unit = ()

    @JsonRequest("workspace/buildTargets")
    def workspaceBuildTargets()
        : CompletableFuture[b.WorkspaceBuildTargetsResult] =
      CompletableFuture.completedFuture(
        new b.WorkspaceBuildTargetsResult(Collections.emptyList())
      )

    @JsonRequest("buildTarget/compile")
    def buildTargetCompile(
        params: b.CompileParams
    ): CompletableFuture[b.CompileResult] = {
      val _ = params
      onCompile()
      CompletableFuture.completedFuture(new b.CompileResult(b.StatusCode.OK))
    }

    @JsonRequest("build/shutdown")
    def buildShutdown(): CompletableFuture[Object] =
      CompletableFuture.completedFuture(null)

    @JsonNotification("build/exit")
    def onBuildExit(): Unit = ()
  }
}
