package tests

import scala.concurrent.Future
import scala.concurrent.Promise

import scala.meta.internal.metals.Directories
import scala.meta.internal.metals.Messages
import scala.meta.internal.metals.MetalsEnrichments._
import scala.meta.internal.metals.RecursivelyDelete
import scala.meta.internal.metals.ServerCommands
import scala.meta.io.AbsolutePath

import bill._
import ch.epfl.scala.bsp4j.BuildTargetIdentifier
import ch.epfl.scala.bsp4j.CompileTask
import ch.epfl.scala.bsp4j.StatusCode
import ch.epfl.scala.bsp4j.TaskId
import ch.epfl.scala.bsp4j.TaskStartDataKind
import ch.epfl.scala.bsp4j.TaskStartParams
import com.google.gson.Gson
import org.eclipse.lsp4j.WorkDoneProgressBegin
import org.eclipse.lsp4j.WorkDoneProgressCancelParams

class BillLspSuite extends BaseLspSuite("bill") {

  def globalBsp: AbsolutePath = workspace.resolve("global-bsp")
  override def bspGlobalDirectories: List[AbsolutePath] =
    List(globalBsp.resolve("bsp"))
  def testRoundtripCompilation(): Future[Unit] = {
    for {
      _ <- initialize(
        """
          |/src/com/App.scala
          |object App {
          |  val x: Int = ""
          |}
        """.stripMargin
      )
      _ <- server.didOpen("src/com/App.scala")
      _ = assertNoDiff(
        client.workspaceDiagnostics,
        """
          |src/com/App.scala:2:16: error: type mismatch;
          | found   : String("")
          | required: Int
          |  val x: Int = ""
          |               ^^
        """.stripMargin,
      )
      _ <- server.didChange("src/com/App.scala")(_ => "object App")
      _ <- server.didSave("src/com/App.scala")
      _ = assertNoDiff(
        client.workspaceDiagnostics,
        "",
      )
    } yield ()
  }

  test("diagnostics") {
    cleanWorkspace()
    Bill.installWorkspace(workspace)
    testRoundtripCompilation()
  }

  test("stale-bloop-prefers-custom-bsp") {
    cleanWorkspace()
    Bill.installWorkspace(workspace)
    // A leftover/committed `.bloop` directory must not override the explicit
    // custom `.bsp/bill.json`. Without the fix this auto-connects to Bloop and
    // Bill never initializes, so Bill's round-trip diagnostics below would be
    // absent. See https://github.com/scalameta/metals/issues/2420
    val bloop = workspace.resolve(".bloop")
    bloop.createDirectories()
    bloop.resolve("bla.json").writeText("{}")
    testRoundtripCompilation()
  }

  test("reconnect-manual") {
    cleanWorkspace()
    Bill.installWorkspace(workspace)
    for {
      _ <- initialize(
        """
          |/src/com/App.scala
          |object App {
          |  val x: Int = ""
          |}
          |/shutdown-trace
          |true
        """.stripMargin
      )
      _ <- server.executeCommand(ServerCommands.DisconnectBuildServer)
      _ <- server.executeCommand(ServerCommands.ConnectBuildServer)
      _ = {
        val logs = workspace
          .resolve(Bill.logName)
          .readText
          .linesIterator
          .filter(_.startsWith("trace:"))
          .mkString("\n")
        assertNoDiff(
          logs,
          // Assert that we can manually shut downn the server, and then
          // manually connect back up with no issues.
          """|trace: initialize
             |trace: shutdown
             |trace: initialize
             |""".stripMargin,
        )
      }
    } yield ()
  }

  test("reconnect-after-disconnect-and-shutdown") {
    cleanWorkspace()
    Bill.installWorkspace(workspace)
    for {
      _ <- initialize(
        """
          |/src/com/App.scala
          |object App {
          |  val x: Int = ""
          |}
          |/shutdown-trace
          |true
        """.stripMargin
      )
      _ <- server.executeCommand(
        ServerCommands.DisconnectBuildServerAndShutdown
      )
      _ <- server.executeCommand(ServerCommands.ConnectBuildServer)
      _ = {
        val logs = workspace
          .resolve(Bill.logName)
          .readText
          .linesIterator
          .filter(_.startsWith("trace:"))
          .mkString("\n")
        assertNoDiff(
          logs,
          // Assert that "Disconnect and shutdown" sends shutdown to the build server,
          // and we can then connect back with no issues.
          """|trace: initialize
             |trace: shutdown
             |trace: initialize
             |""".stripMargin,
        )
      }
    } yield ()
  }

  test("reconnect") {
    cleanWorkspace()
    Bill.installWorkspace(workspace)
    for {
      _ <- initialize(
        """
          |/src/com/App.scala
          |object App {
          |  val x: Int = ""
          |}
          |/shutdown-trace
          |true
        """.stripMargin
      )
      _ <- server.executeCommand(ServerCommands.ConnectBuildServer)
      _ <- server.executeCommand(ServerCommands.ConnectBuildServer)
      _ = {
        val logs = workspace
          .resolve(Bill.logName)
          .readText
          .linesIterator
          .filter(_.startsWith("trace:"))
          .mkString("\n")
        assertNoDiff(
          logs,
          // Assert that "Connect to build server" waits for the shutdown
          // response from the build server before sending "initialize".
          // Essentially the same from above without needing to manually
          // disconnect first
          """|trace: initialize
             |trace: shutdown
             |trace: initialize
             |trace: shutdown
             |trace: initialize
             |""".stripMargin,
        )
      }
    } yield ()
  }

  test("automatic-reconnect".flaky) {
    cleanWorkspace()
    Bill.installWorkspace(workspace)
    for {
      _ <- initialize(
        """
          |/src/com/App.scala
          |object App {
          |  val x: Int = ""
          |}
          |/first-shutdown-timeout
          |2000
          |/shutdown-trace
          |true
        """.stripMargin
      )
      _ <- Future { Thread.sleep(3000) }
      _ <- server.didOpen("src/com/App.scala")
      _ = assertNoDiff(
        client.workspaceDiagnostics,
        """
          |src/com/App.scala:2:16: error: type mismatch;
          | found   : String("")
          | required: Int
          |  val x: Int = ""
          |               ^^
        """.stripMargin,
      )
      _ <- server.didChange("src/com/App.scala")(_ => "object App")
      _ <- server.didSave("src/com/App.scala")
      _ = assertNoDiff(
        client.workspaceDiagnostics,
        "",
      )
      _ = {
        val logs = workspace
          .resolve(Directories.log)
          .readText
          .linesIterator
          .filter(_.startsWith("trace:"))
          .mkString("\n")
        assertNoDiff(
          logs,
          // Assert that "Connect to build server" waits for the shutdown
          // response from the build server before sending "initialize".
          """|trace: initialize
             |trace: initialize
             |""".stripMargin,
        )
      }
    } yield ()
  }

  test("global") {
    RecursivelyDelete(globalBsp)
    cleanWorkspace()
    Bill.installGlobal(globalBsp)
    testRoundtripCompilation()
  }

  def testSelectServerDialogue(): Future[Unit] = {
    // when asked, choose the Bob build tool
    client.selectBspServer = { actions =>
      actions.find(_.getTitle == "Bob").get
    }
    for {
      _ <- initialize(
        """
          |/src/App.scala
          |object App {}
        """.stripMargin
      )
      _ = assertNoDiff(
        client.workspaceMessageRequests,
        List(
          Messages.ChooseBuildTool.message,
          Messages.BspSwitch.message,
          Messages.CheckDoctor.allProjectsMisconfigured,
        ).mkString("\n"),
      )
    } yield ()
  }

  test("conflict") {
    cleanWorkspace()
    Bill.installWorkspace(workspace, "Bill")
    Bill.installWorkspace(workspace, "Bob")
    testSelectServerDialogue()
  }

  test("mix") {
    cleanWorkspace()
    RecursivelyDelete(globalBsp)
    Bill.installWorkspace(workspace, "Bill")
    Bill.installGlobal(globalBsp, "Bob")
    testSelectServerDialogue()
  }

  private def pollUntil(condition: => Boolean): Unit = {
    var retries = 500
    while (!condition && retries > 0) {
      Thread.sleep(10)
      retries -= 1
    }
  }

  test("finished-compile-request-ends-compile-progress") {
    cleanWorkspace()
    Bill.installWorkspace(workspace)
    def ongoing = client.ongoingCompilations
    for {
      _ <- initialize(
        """|/src/com/App.scala
           |object App {}
           |/no-task-finish
           |true
           |""".stripMargin
      )
      // Bill starts a compile task but never sends `build/taskFinish` for it,
      // the progress must end once the compile request itself completes
      result <- server.server.compilations
        .compileFile(workspace.resolve("src/com/App.scala"))
      _ = assertEquals(result.getStatusCode(), StatusCode.OK)
      _ = pollUntil(
        client.beginProgressMessages.contains("Compiling id") && ongoing.isEmpty
      )
      _ = assert(
        client.beginProgressMessages.contains("Compiling id"),
        "the compilation should have shown a 'Compiling id' progress",
      )
      _ = assertEquals(
        ongoing,
        Nil,
        "every 'Compiling' progress must end when its compile request completes",
      )
    } yield ()
  }

  test("disconnect-ends-compile-progress") {
    cleanWorkspace()
    Bill.installWorkspace(workspace)
    def ongoing = client.ongoingCompilations
    for {
      _ <- initialize(
        """|/src/com/App.scala
           |object App {}
           |/hang-compile
           |true
           |""".stripMargin
      )
      // Bill hangs on this compile request forever, do not await it
      pendingCompilation = server.server.compilations
        .compileFile(workspace.resolve("src/com/App.scala"))
      _ = pollUntil(ongoing.nonEmpty)
      _ = assertEquals(ongoing, List("Compiling id"))
      _ <- server.executeCommand(ServerCommands.DisconnectBuildServer)
      _ = pollUntil(ongoing.isEmpty)
      _ = assertEquals(
        ongoing,
        Nil,
        "every 'Compiling' progress must end after disconnecting from the build server",
      )
      result <- pendingCompilation
      _ = assertEquals(result.getStatusCode(), StatusCode.CANCELLED)
    } yield ()
  }

  test("unexpected-disconnect-ends-compile-progress") {
    cleanWorkspace()
    Bill.installWorkspace(workspace)
    def ongoing = client.ongoingCompilations
    for {
      _ <- initialize(
        """|/src/com/App.scala
           |object App {}
           |""".stripMargin
      )
      // Simulate a compile task not initiated via `Compilations.compile`
      // (e.g. triggered by `buildTarget/run` or an external Bloop client).
      _ = {
        val taskStart = new TaskStartParams(new TaskId("external-compile"))
        taskStart.setMessage("Compiling id")
        taskStart.setDataKind(TaskStartDataKind.COMPILE_TASK)
        taskStart.setData(
          new Gson().toJsonTree(
            new CompileTask(new BuildTargetIdentifier("id"))
          )
        )
        server.server.buildClient.buildTaskStart(taskStart)
      }
      _ = pollUntil(ongoing.nonEmpty)
      _ = assertEquals(ongoing, List("Compiling id"))
      // Kill the Bill subprocess directly without invoking DisconnectBuildServer
      // so reconnect runs through `BuildServerConnection.reconnect()`.
      _ = server.server.bspSession.get.main.cancel()
      _ = pollUntil(ongoing.isEmpty)
      _ = assertEquals(
        ongoing,
        Nil,
        "every 'Compiling' progress must end when the build server disconnects unexpectedly",
      )
    } yield ()
  }

  test("cancelling-compile-progress-cancels-compilation") {
    cleanWorkspace()
    Bill.installWorkspace(workspace)
    def ongoing = client.ongoingCompilations
    val compileProgress = Promise[WorkDoneProgressCancelParams]()
    client.onWorkDoneProgressStart = (title, cancelParams) =>
      if (title == "Compiling id") compileProgress.trySuccess(cancelParams)
    for {
      _ <- initialize(
        """|/src/com/App.scala
           |object App {}
           |/hang-compile
           |true
           |""".stripMargin
      )
      // Bill hangs on this compile request forever, do not await it
      pendingCompilation = server.server.compilations
        .compileFile(workspace.resolve("src/com/App.scala"))
      cancelParams <- compileProgress.future
      _ = pollUntil(ongoing.nonEmpty)
      _ = assertEquals(ongoing, List("Compiling id"))
      _ = assert(
        client.progressParams.asScala.exists { params =>
          params.getValue().isLeft() && (params.getValue().getLeft() match {
            case begin: WorkDoneProgressBegin =>
              begin.getTitle() == "Compiling id" && begin.getCancellable()
            case _ => false
          })
        },
        "the 'Compiling' progress must be cancellable in the editor",
      )
      _ = server.fullServer.didCancelWorkDoneProgress(cancelParams)
      _ = pollUntil(ongoing.isEmpty)
      _ = assertEquals(
        ongoing,
        Nil,
        "cancelling a 'Compiling' progress must end it",
      )
      result <- pendingCompilation
      _ = assertEquals(result.getStatusCode(), StatusCode.CANCELLED)
      _ = client.onWorkDoneProgressStart = (_, _) => {}
    } yield ()
  }

  test("cancel-compile") {
    val cancelPattern =
      """Sending notification '\$\/cancelRequest'\s*Params: \{\s*\"id\": \"([0-9]+)\"\s*\}""".r
    cleanWorkspace()
    Bill.installWorkspace(workspace, "Bill")
    def trace = workspace.resolve(".metals/bsp.trace.json").readText
    for {
      _ <- initialize(
        """|/src/com/App.scala
           |object App {
           |  val x: Int = 1
           |}
           |/.metals/bsp.trace.json
           |""".stripMargin
      )
      (compileReport, _) <- server.server.compilations
        .compileFile(workspace.resolve("src/com/App.scala"))
        .zip {
          // wait until the compilation start
          while (!trace.contains(s"buildTarget/compile")) {
            Thread.sleep(1)
          }
          server.executeCommand(ServerCommands.CancelCompile)
        }
      _ = assertEquals(compileReport.getStatusCode(), StatusCode.CANCELLED)
      // wait for all the side effect (`onComplete`) actions of cancellation to happen
      _ = Thread.sleep(1000)
      currentTrace = trace
      cancelMatch = cancelPattern.findFirstMatchIn(currentTrace)
      _ = assert(cancelMatch.nonEmpty, trace)
      cancelId = cancelMatch.get.group(1)
      _ = assert(currentTrace.contains(s"buildTarget/compile - ($cancelId)"))
      compileReport <- server.server.compilations
        .compileFile(workspace.resolve("src/com/App.scala"))
      _ = assertEquals(compileReport.getStatusCode(), StatusCode.OK)
    } yield ()
  }
}
