package scala.meta.bench

import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

import scala.compiletime.uninitialized
import scala.concurrent.ExecutionContext
import scala.jdk.CollectionConverters._

import scala.meta.internal.metals.Buffers
import scala.meta.internal.metals.logging.MetalsLogger
import scala.meta.io.AbsolutePath
import scala.meta.metals.MetalsLanguageServer

import org.eclipse.lsp4j.InitializeParams
import org.eclipse.lsp4j.InitializedParams
import org.eclipse.lsp4j.WorkspaceFolder
import org.openjdk.jmh.annotations.Benchmark
import org.openjdk.jmh.annotations.BenchmarkMode
import org.openjdk.jmh.annotations.Mode
import org.openjdk.jmh.annotations.OutputTimeUnit
import org.openjdk.jmh.annotations.Param
import org.openjdk.jmh.annotations.Scope
import org.openjdk.jmh.annotations.Setup
import org.openjdk.jmh.annotations.State
import org.openjdk.jmh.annotations.TearDown
import tests.TestingClient

@State(Scope.Benchmark)
class ServerInitializeBench {

  // Replace with path to local directory that you want to benchmark.
  @Param(Array("/Users/olafurpg/dev/prisma/server"))
  var workspace: String = uninitialized

  var ex: ExecutorService = uninitialized
  var sh: ScheduledExecutorService = uninitialized

  @Setup
  def setup(): Unit = {
    ex = Executors.newCachedThreadPool()
    sh = Executors.newSingleThreadScheduledExecutor()
  }
  @TearDown
  def teardown(): Unit = {
    ex.shutdown()
    sh.shutdown()
  }

  @Benchmark
  @BenchmarkMode(Array(Mode.SingleShotTime))
  @OutputTimeUnit(TimeUnit.SECONDS)
  def run(): Unit = {
    val path = AbsolutePath(workspace)
    val buffers = Buffers()
    val client = new TestingClient(path, buffers)
    MetalsLogger.updateDefaultFormat()
    val ec = ExecutionContext.fromExecutorService(ex)
    val server = new MetalsLanguageServer(ec, sh)
    server.connectToLanguageClient(client)
    val initialize = new InitializeParams
    initialize.setWorkspaceFolders(
      List(new WorkspaceFolder(path.toURI.toString, "root")).asJava
    )
    server.initialize(initialize).get()
    server.initialized(new InitializedParams).get()
    server.shutdown().get()
  }

}
