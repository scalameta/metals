package bill

import java.io.File
import java.io.PrintStream
import java.io.PrintWriter
import java.net.URI
import java.net.URLClassLoader
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardOpenOption
import java.util
import java.util.Collections
import java.util.ServiceLoader
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.stream.Collectors

import scala.collection.mutable
import scala.compiletime.uninitialized
import scala.concurrent.Await
import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.Future
import scala.concurrent.duration.Duration
import scala.util.Try
import scala.util.control.NonFatal

import scala.meta.internal.metals.BuildInfo
import scala.meta.internal.metals.CoursierHelpers
import scala.meta.internal.metals.Directories
import scala.meta.internal.metals.MetalsEnrichments.*
import scala.meta.internal.metals.PositionSyntax.*
import scala.meta.internal.metals.RecursivelyDelete
import scala.meta.internal.mtags
import scala.meta.io.AbsolutePath

import bill.api.BillCompiler
import bill.api.BillCompilerFactory
import bill.api.BillDiagnostic
import bill.api.BillDiagnostic.Severity
import bill.api.BillSource
import ch.epfl.scala.bsp4j as b
import ch.epfl.scala.bsp4j.*
import com.google.gson.GsonBuilder
import coursierapi.Dependency
import org.eclipse.lsp4j.jsonrpc.Launcher

/**
 * Bill is a basic build tool that implements BSP server discovery for testing purposes.
 *
 * If you are looking to implement a build server, then some parts of Bill might
 * of interest to you:
 *
 * - server discovery installation of `.bsp/bill.json` files
 * - custom Scala compiler reporter to produce BSP diagnostics.
 *
 * You can try bill by running the main method:
 *
 * {{{
 *  $ bill help
 *  usage: bill install (create server discovery file in .bsp/bill.json)
 *         bill bsp     (start BSP server)
 *         bill help    (print this help)
 *         bill compile (start BSP client and run a single compilation request)
 * }}}
 *
 * Bill is otherwise a pretty crappy build tool:
 *
 * - only one target with `src/` source directory and `out/` class directory
 * - no incremental compilation, every compilation is a clean compile.
 */
object Bill {
  val logName = ".bill-metals.log"

  /**
   * Runs the Scala 2.13 compiler in a separate classloader.
   *
   * It fails with `NoSuchMethodError` next to the Scala 3 standard library of
   * Scala 3.8+, which is what the Bill process runs with.
   */
  private class Scala2Compiler(classpath: String, outDir: String) {
    private val loader = new URLClassLoader(
      tests.BuildInfo.billCompilerClasspath.map(_.toURI.toURL).toArray,
      new SharedApiClassLoader,
    )
    private val compiler = ServiceLoader
      .load(classOf[BillCompilerFactory], loader)
      .iterator()
      .next()
      .create(classpath, outDir)

    def compile(sources: List[BillSource]): List[BillDiagnostic] =
      compiler.compile(sources.asJava).asScala.toList

    def hasErrors: Boolean = compiler.hasErrors()
  }

  /**
   * Gives the classloader of the compiler the classes of `bill-api` from Bill
   * and nothing else, so that both sides see the same interface.
   */
  private class SharedApiClassLoader
      extends ClassLoader(ClassLoader.getPlatformClassLoader) {
    override protected def loadClass(
        name: String,
        resolve: Boolean,
    ): Class[?] =
      if (name.startsWith("bill.api."))
        classOf[BillCompiler].getClassLoader.loadClass(name)
      else super.loadClass(name, resolve)
  }

  class Server() extends BuildServer with ScalaBuildServer {

    override def onRunReadStdin(params: ReadParams): Unit = ()

    private var sleepBeforePingResponse: Option[Duration] = None
    val languages: util.List[String] = Collections.singletonList("scala")
    var client: BuildClient = uninitialized
    def onConnectWithClient(server: BuildClient): Unit =
      client = server
    var workspace: Path = Paths.get(".").toAbsolutePath.normalize()

    def billLog: AbsolutePath = {
      val logFile = AbsolutePath(workspace.resolve(logName))
      logFile.touch()
      logFile
    }

    // Returns true if we're tracing shutdown requests, used for testing purposes.
    def isShutdownTrace(): Boolean = {
      Files.isRegularFile(workspace.resolve("shutdown-trace"))
    }

    def firstShutdownTimeout(): Option[Long] = {
      val fileName = "first-shutdown-timeout"
      val shouldShutdown =
        Files.isRegularFile(workspace.resolve(fileName))
      if (shouldShutdown) {
        val timeout = Try {
          Files
            .readAllLines(workspace.resolve(fileName))
            .asScala
            .headOption
            .mkString
            .trim()
            .toLong
        }.toOption
        Files.delete(workspace.resolve(fileName))
        timeout
      } else {
        None
      }
    }
    def src: Path = workspace.resolve("src")
    def scalaJars: util.List[String] =
      compilerClasspath
        .filter(_.getFileName.toString.startsWith("scala-"))
        .map(_.toUri.toString)
        .toList
        .asJava
    val target: BuildTarget = {
      val scalaTarget = new ScalaBuildTarget(
        "org.scala-lang",
        mtags.BuildInfo.scalaCompilerVersion,
        "2.12",
        ScalaPlatform.JVM,
        scalaJars,
      )
      val id = new BuildTargetIdentifier("id")
      val capabilities = new BuildTargetCapabilities()
      capabilities.setCanCompile(true)
      capabilities.setCanDebug(false)
      capabilities.setCanRun(false)
      capabilities.setCanTest(false)
      val result = new BuildTarget(
        id,
        Collections.singletonList("tag"),
        languages,
        Collections.emptyList(),
        capabilities,
      )
      result.setDisplayName("id")
      result.setData(scalaTarget)
      result.setDataKind("scala")
      result
    }
    val out: AbsolutePath = AbsolutePath(workspace.resolve("out.jar"))
    Files.createDirectories(out.toNIO.getParent())
    private lazy val scala2Compiler = new Scala2Compiler(
      compilerClasspath.map(_.toString).mkString(File.pathSeparator),
      out.toString,
    )

    override def buildInitialize(
        params: InitializeBuildParams
    ): CompletableFuture[InitializeBuildResult] = {
      Future {
        workspace = Paths.get(URI.create(params.getRootUri))
        if (isShutdownTrace()) {
          billLog.appendText("trace: initialize\n")
        }
        val capabilities = new BuildServerCapabilities
        capabilities.setCompileProvider(new CompileProvider(languages))
        capabilities.setCanReload(true)
        capabilities.setDependencyModulesProvider(true)
        new InitializeBuildResult("Bill", "1.0", "2.0.0-M2", capabilities)
      }.logError("initialize").asJava
    }
    override def workspaceReload(): CompletableFuture[Object] = {
      Future {
        val event = new BuildTargetEvent(target.getId)
        event.setKind(BuildTargetEventKind.CHANGED)
        client.onBuildTargetDidChange(
          new DidChangeBuildTarget(List(event).asJava)
        )
        null: Object
      }.logError("workspaceReload").asJava
    }
    override def onBuildInitialized(): Unit = {}
    override def buildShutdown(): CompletableFuture[AnyRef] = {
      if (isShutdownTrace()) {
        // Artifically delay shutdown to test that running "Connect to build server"
        // waits for the shutdown request to respond before initializing a new build
        // server connection.
        Thread.sleep(1000)
        billLog.appendText("trace: shutdown\n")
      }
      CompletableFuture.completedFuture(null)
    }
    override def onBuildExit(): Unit = {
      System.exit(0)
    }
    override def workspaceBuildTargets()
        : CompletableFuture[WorkspaceBuildTargetsResult] = {
      CompletableFuture.completedFuture {
        new WorkspaceBuildTargetsResult(Collections.singletonList(target))
      }
    }
    override def buildTargetSources(
        params: SourcesParams
    ): CompletableFuture[SourcesResult] = {
      Files.createDirectories(src)
      CompletableFuture.completedFuture {
        new SourcesResult(
          List(
            new SourcesItem(
              target.getId,
              List(
                new SourceItem(
                  src.toUri.toString,
                  SourceItemKind.DIRECTORY,
                  false,
                )
              ).asJava,
            )
          ).asJava
        )
      }
    }
    override def buildTargetInverseSources(
        params: InverseSourcesParams
    ): CompletableFuture[InverseSourcesResult] = ???
    override def buildTargetOutputPaths(
        params: OutputPathsParams
    ): CompletableFuture[OutputPathsResult] = ???
    override def buildTargetDependencySources(
        params: DependencySourcesParams
    ): CompletableFuture[DependencySourcesResult] = {
      val scalaLib = Dependency.of(
        "org.scala-lang",
        "scala-library",
        mtags.BuildInfo.scalaCompilerVersion,
      )

      CompletableFuture.completedFuture {
        val sources = coursierapi.Fetch
          .create()
          .withDependencies(scalaLib)
          .addRepositories(CoursierHelpers.defaultRepositories*)
          .fetch()
          .map(_.toPath)
          .asScala

        new DependencySourcesResult(
          List(
            new DependencySourcesItem(
              target.getId,
              sources.map(_.toUri.toString).asJava,
            )
          ).asJava
        )
      }
    }
    override def buildTargetResources(
        params: ResourcesParams
    ): CompletableFuture[ResourcesResult] = ???

    private val hasError = mutable.Set.empty[String]
    def publishDiagnostics(compilerDiagnostics: List[BillDiagnostic]): Unit = {
      val byFile = compilerDiagnostics.groupBy(_.uri())
      val fixedErrors = hasError.filterNot(byFile.contains)
      fixedErrors.foreach { uri =>
        client.onBuildPublishDiagnostics(
          new PublishDiagnosticsParams(
            new TextDocumentIdentifier(uri),
            target.getId,
            List().asJava,
            true,
          )
        )
      }
      hasError --= fixedErrors
      byFile.foreach { (uri, rows) =>
        val diagnostics = rows.map { d =>
          val range = new b.Range(
            new b.Position(d.startLine(), d.startColumn()),
            new b.Position(d.endLine(), d.endColumn()),
          )
          val diagnostic = new Diagnostic(range, d.message())
          diagnostic.setSeverity(d.severity() match {
            case Severity.ERROR => DiagnosticSeverity.ERROR
            case Severity.WARNING => DiagnosticSeverity.WARNING
            case Severity.INFO => DiagnosticSeverity.INFORMATION
            case Severity.HINT => DiagnosticSeverity.HINT
          })
          diagnostic
        }
        val params =
          new PublishDiagnosticsParams(
            new TextDocumentIdentifier(uri),
            target.getId,
            diagnostics.asJava,
            true,
          )
        client.onBuildPublishDiagnostics(params)
        hasError += uri
      }
    }

    override def buildTargetCompile(
        params: CompileParams
    ): CompletableFuture[CompileResult] = {
      if (params.getTargets().isEmpty()) {
        sleepBeforePingResponse.foreach(duration =>
          Thread.sleep(duration.toMillis)
        )
      }
      CompletableFuture.completedFuture {
        val sources: List[BillSource] =
          if (Files.isDirectory(src)) {
            Files
              .walk(src)
              .collect(Collectors.toList())
              .asScala
              .iterator
              .filter(_.getFileName.toString.endsWith(".scala"))
              .map(path => {
                val text =
                  new String(Files.readAllBytes(path), StandardCharsets.UTF_8)
                new BillSource(path.toUri.toString, text)
              })
              .toList
          } else {
            Nil
          }
        publishDiagnostics(scala2Compiler.compile(sources))
        val exit =
          if (scala2Compiler.hasErrors) StatusCode.ERROR
          else StatusCode.OK
        new CompileResult(exit)
      }
    }
    override def buildTargetTest(
        params: TestParams
    ): CompletableFuture[TestResult] = ???
    override def buildTargetRun(
        params: RunParams
    ): CompletableFuture[RunResult] = ???
    override def buildTargetCleanCache(
        params: CleanCacheParams
    ): CompletableFuture[CleanCacheResult] = {
      CompletableFuture.completedFuture {
        val count = RecursivelyDelete(out)
        val plural = if (count != 1) "s" else ""
        val result = new CleanCacheResult(true)
        result.setMessage(s"deleted $count file$plural")
        result
      }
    }

    override def buildTargetScalacOptions(
        params: ScalacOptionsParams
    ): CompletableFuture[ScalacOptionsResult] = {
      CompletableFuture.completedFuture {
        new ScalacOptionsResult(
          List(
            new ScalacOptionsItem(
              target.getId,
              List().asJava,
              scalaJars,
              out.toURI.toASCIIString,
            )
          ).asJava
        )
      }
    }
    override def buildTargetScalaTestClasses(
        params: ScalaTestClassesParams
    ): CompletableFuture[ScalaTestClassesResult] =
      Future.successful(new ScalaTestClassesResult(List.empty.asJava)).asJava
    override def buildTargetScalaMainClasses(
        params: ScalaMainClassesParams
    ): CompletableFuture[ScalaMainClassesResult] = {
      params.getTargets().asScala.toList match {
        case List(break, time) if break.getUri == "break" =>
          sleepBeforePingResponse = Try(Duration(time.getUri)).toOption
        case _ =>
      }
      Future.successful(new ScalaMainClassesResult(List.empty.asJava)).asJava
    }

    // Returns true when tests request a nonempty DependencyModulesResult
    // whose per-target module lists are empty (classpath fallback path).
    def hasEmptyDependencyModuleLists(): Boolean = {
      Files.isRegularFile(
        workspace.resolve("bill-empty-dependency-module-lists")
      )
    }

    override def buildTargetDependencyModules(
        params: DependencyModulesParams
    ): CompletableFuture[DependencyModulesResult] = {
      CompletableFuture.completedFuture {
        if (hasEmptyDependencyModuleLists()) {
          val item =
            new DependencyModulesItem(target.getId, Collections.emptyList())
          new DependencyModulesResult(Collections.singletonList(item))
        } else {
          new DependencyModulesResult(Collections.emptyList())
        }
      }
    }

    override def debugSessionStart(
        params: DebugSessionParams
    ): CompletableFuture[DebugSessionAddress] = ???

  }

  /**
   * The classpath of the sources that Bill compiles: the one it runs with,
   * but with the Scala 2.13 standard library instead of the Scala 3 one.
   */
  def compilerClasspath: Seq[Path] = {
    val scala213Library = tests.BuildInfo.billCompilerClasspath
      .map(_.toPath)
      .filter(_.getFileName.toString.startsWith("scala-library-2.13"))
    myClasspath.filterNot { path =>
      val name = path.getFileName.toString
      name.startsWith("scala-library-3.") || name.startsWith("scala3-library_3")
    } ++ scala213Library
  }

  def myClasspath: Seq[Path] =
    System
      .getProperty("java.class.path")
      .split(java.io.File.pathSeparator)
      .map(Paths.get(_))
      .toSeq

  def cwd: Path = Paths.get(System.getProperty("user.dir"))

  def handleBsp(): Unit = {
    val stdout = System.out
    val stdin = System.in
    val home = Paths.get(".bill").toAbsolutePath
    Files.createDirectories(home)
    val executor = Executors.newCachedThreadPool()
    val log = home.resolve("bill.log")
    val trace = home.resolve("bill.trace.json")
    val logStream = new PrintStream(
      Files.newOutputStream(
        log,
        StandardOpenOption.CREATE,
        StandardOpenOption.TRUNCATE_EXISTING,
      )
    )
    System.setOut(logStream)
    System.setErr(logStream)
    try {
      val server = new Server()
      val traceWrites = new PrintWriter(
        Files.newOutputStream(
          trace,
          StandardOpenOption.CREATE,
          StandardOpenOption.TRUNCATE_EXISTING,
        )
      )
      val launcher = new Launcher.Builder[BuildClient]()
        .traceMessages(traceWrites)
        .setOutput(stdout)
        .setInput(stdin)
        .setLocalService(server)
        .setRemoteInterface(classOf[BuildClient])
        .setExecutorService(executor)
        .create()
      server.client = launcher.getRemoteProxy
      val listening = launcher.startListening()
      server.firstShutdownTimeout().foreach { timeout =>
        Future {
          Thread.sleep(timeout)
          System.exit(1)
        }
      }
      listening.get()
    } catch {
      case NonFatal(e) =>
        e.printStackTrace(stdout)
        e.printStackTrace(logStream)
        System.exit(1)
    } finally {
      executor.shutdown()
    }
    stdout.println("error: abnormal exit path")
    println(s"error: abnormal exit path")
  }

  /**
   * Installed this build tool only for the local workspace
   */
  def installWorkspace(
      directory: AbsolutePath,
      name: String = "Bill",
  ): Unit = {
    handleInstall(directory.resolve(Directories.bsp), name)
  }

  /**
   * Installed this build server globally for the machine
   */
  def installGlobal(
      directory: AbsolutePath,
      name: String = "Bill",
  ): Unit = {
    handleInstall(directory.resolve("bsp"), name)
  }

  private def handleInstall(
      directory: AbsolutePath,
      name: String = "Bill",
  ): Unit = {
    val java =
      Paths.get(System.getProperty("java.home")).resolve("bin").resolve("java")
    val classpath = myClasspath.mkString(File.pathSeparator)
    val details = new BspConnectionDetails(
      name,
      List(
        java.toString,
        "-classpath",
        classpath,
        "bill.Bill",
        "bsp",
      ).asJava,
      BuildInfo.metalsVersion,
      BuildInfo.bspVersion,
      List("scala").asJava,
    )
    val json = new GsonBuilder().setPrettyPrinting().create().toJson(details)
    val bspJson = directory.resolve(s"${name.toLowerCase()}.json")
    directory.createDirectories()
    bspJson.writeText(json)
    println(s"installed: $bspJson")
  }

  def handleCompile(wd: Path): Unit = {
    import scala.concurrent.ExecutionContext.Implicits.global
    import scala.meta.internal.metals.MetalsEnrichments.*
    val server = new Server()
    val client = new BuildClient {

      override def onRunPrintStdout(params: PrintParams): Unit = ???

      override def onRunPrintStderr(params: PrintParams): Unit = ???

      override def onBuildShowMessage(params: ShowMessageParams): Unit = ???
      override def onBuildLogMessage(params: LogMessageParams): Unit = ???
      override def onBuildTaskStart(params: TaskStartParams): Unit = ???
      override def onBuildTaskProgress(params: TaskProgressParams): Unit = ???
      override def onBuildTaskFinish(params: TaskFinishParams): Unit = ???
      override def onBuildPublishDiagnostics(
          params: PublishDiagnosticsParams
      ): Unit = {
        val path = params.getTextDocument.getUri.toAbsolutePath
        val input = path.toInput
        params.getDiagnostics.asScala.foreach { diag =>
          diag.getRange.toMeta(input).foreach { pos =>
            val message = pos
              .formatMessage(
                diag.getSeverity.toString.toLowerCase(),
                diag.getMessage,
              )
              .stripLineEnd
            println(message)
          }
        }
      }
      override def onBuildTargetDidChange(params: DidChangeBuildTarget): Unit =
        ???
    }
    server.onConnectWithClient(client)
    val result = for {
      _ <-
        server
          .buildInitialize(
            new InitializeBuildParams(
              "Metals",
              BuildInfo.metalsVersion,
              BuildInfo.bspVersion,
              wd.toUri.toString,
              new BuildClientCapabilities(
                Collections.singletonList("scala")
              ),
            )
          )
          .asScala
      _ = server.onBuildInitialized()
      buildTargets <- server.workspaceBuildTargets().asScala
      _ <-
        server
          .buildTargetCompile(
            new CompileParams(buildTargets.getTargets.map(_.getId))
          )
          .asScala
    } yield ()
    Await.result(result, Duration("1min"))
  }

  def handleHelp(): Unit = {
    println(
      s"""bill v${BuildInfo.metalsVersion}
         |usage: bill install (create server discovery file in .bsp/bill.json)
         |       bill bsp     (start BSP server)
         |       bill help    (print this help)
         |       bill compile (start BSP client and run a single compilation request)
       """.stripMargin
    )
  }

  def main(args: Array[String]): Unit = {
    args.toList match {
      case List("help" | "--help" | "-help" | "-h") => handleHelp()
      case List("install") => handleInstall(AbsolutePath(cwd))
      case List("bsp") => handleBsp()
      case List("compile") => handleCompile(cwd)
      case List("compile", wd) => handleCompile(Paths.get(wd))
      case unknown =>
        println(s"Invalid arguments: ${unknown.mkString(" ")}")
        handleHelp()
        System.exit(1)
    }
  }
}
