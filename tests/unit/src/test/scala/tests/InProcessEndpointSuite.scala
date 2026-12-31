package tests

import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

import scala.concurrent.ExecutionContext
import scala.concurrent.Promise

import scala.meta.internal.metals.OutOfMemory
import scala.meta.internal.metals.buildserver.InProcessEndpoint

import ch.epfl.scala.bsp4j as b
import org.eclipse.lsp4j as l
import org.eclipse.lsp4j.jsonrpc.services.JsonNotification
import org.eclipse.lsp4j.jsonrpc.services.JsonRequest

class InProcessEndpointSuite extends munit.FunSuite {
  import InProcessEndpointSuite.*
  given ExecutionContext = ExecutionContext.global

  private def connect(
      server: TestServerImpl,
      client: TestClient = new TestClient,
  ) =
    InProcessEndpoint.connect(
      server,
      classOf[TestServer],
      client,
      classOf[b.BuildClient],
    )

  private val params = new b.ScalacOptionsParams(
    java.util.List.of(new b.BuildTargetIdentifier("a"))
  )

  test("request-is-not-serialized") {
    val (server, _) = connect(new TestServerImpl)
    val result = server.echo(params).get(5, TimeUnit.SECONDS)
    assert(result eq params, "the same instance should be returned")
  }

  test("notification-converts-parameters") {
    val client = new TestClient
    val (_, clientProxy) = connect(new TestServerImpl, client)
    clientProxy.onBuildLogMessage(
      new b.LogMessageParams(b.MessageType.WARNING, "hello")
    )
    val received = scala.concurrent.Await.result(
      client.logged.future,
      scala.concurrent.duration.Duration(5, TimeUnit.SECONDS),
    )
    assertEquals(received.getMessage, "hello")
    assertEquals(received.getType, l.MessageType.Warning)
  }

  test("cancel-propagates") {
    val impl = new TestServerImpl
    val (server, _) = connect(impl)
    val result = server.pending(params)
    val cancelled = new AtomicReference[Boolean](false)
    impl.pendingResult.whenComplete((_, _) =>
      cancelled.set(impl.pendingResult.isCancelled)
    )
    // wait until the request reached the server
    while (impl.pendingResult.getNumberOfDependents() < 2) Thread.sleep(10)
    result.cancel(true)
    assert(cancelled.get(), "server request should be cancelled")
  }

  test("failure-propagates") {
    val (server, _) = connect(new TestServerImpl)
    val error = intercept[java.util.concurrent.ExecutionException](
      server.fail(params).get(5, TimeUnit.SECONDS)
    )
    assert(error.getCause.isInstanceOf[IllegalStateException], error)
    assertEquals(error.getCause.getMessage, "boom")
  }

  test("out-of-memory-fails-request-and-is-rethrown") {
    val rethrown = Promise[Throwable]()
    val pool = Executors.newCachedThreadPool { (task: Runnable) =>
      val thread = new Thread(task)
      thread.setDaemon(true)
      thread.setUncaughtExceptionHandler((_, e) => rethrown.trySuccess(e))
      thread
    }
    given ExecutionContext =
      ExecutionContext.fromExecutor((task: Runnable) => pool.execute(task))
    val (server, _) = InProcessEndpoint.connect(
      new TestServerImpl,
      classOf[TestServer],
      new TestClient,
      classOf[b.BuildClient],
    )
    val error = intercept[java.util.concurrent.ExecutionException](
      server.outOfMemory(params).get(5, TimeUnit.SECONDS)
    )
    assert(OutOfMemory.unapply(error).isDefined, error)
    val thrown = scala.concurrent.Await.result(
      rethrown.future,
      scala.concurrent.duration.Duration(5, TimeUnit.SECONDS),
    )
    assert(thrown.isInstanceOf[OutOfMemoryError], thrown)
    // the connection is still usable
    assert(server.echo(params).get(5, TimeUnit.SECONDS) eq params)
    pool.shutdown()
  }
}

object InProcessEndpointSuite {
  trait TestServer {
    @JsonRequest("test/echo")
    def echo(
        params: b.ScalacOptionsParams
    ): CompletableFuture[b.ScalacOptionsParams]

    @JsonRequest("test/pending")
    def pending(params: b.ScalacOptionsParams): CompletableFuture[Object]

    @JsonRequest("test/fail")
    def fail(params: b.ScalacOptionsParams): CompletableFuture[Object]

    @JsonRequest("test/outOfMemory")
    def outOfMemory(params: b.ScalacOptionsParams): CompletableFuture[Object]
  }

  class TestServerImpl extends TestServer {
    val pendingResult = new CompletableFuture[Object]()
    def echo(
        params: b.ScalacOptionsParams
    ): CompletableFuture[b.ScalacOptionsParams] =
      CompletableFuture.completedFuture(params)
    def pending(params: b.ScalacOptionsParams): CompletableFuture[Object] =
      pendingResult
    def fail(params: b.ScalacOptionsParams): CompletableFuture[Object] =
      CompletableFuture.failedFuture(new IllegalStateException("boom"))
    def outOfMemory(
        params: b.ScalacOptionsParams
    ): CompletableFuture[Object] =
      throw new OutOfMemoryError("Java heap space")
  }

  /** Uses lsp4j types for the same notification, like MetalsBuildClient. */
  class TestClient {
    val logged: Promise[l.MessageParams] = Promise[l.MessageParams]()
    @JsonNotification("build/logMessage")
    def onLog(params: l.MessageParams): Unit = logged.trySuccess(params)
  }
}
