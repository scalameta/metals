package tests

import scala.concurrent.Future

import scala.meta.internal.metals.Directories
import scala.meta.internal.metals.Messages
import scala.meta.internal.metals.MetalsEnrichments.*
import scala.meta.internal.metals.RecursivelyDelete
import scala.meta.internal.metals.ServerCommands
import scala.meta.io.AbsolutePath

import bill.*
import ch.epfl.scala.bsp4j.StatusCode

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

  test("automatic-reconnect-resets-compiled-targets") {
    cleanWorkspace()
    Bill.installWorkspace(workspace)
    val path = "src/com/App.scala"
    // resolved once, since build targets are reimported when reconnecting
    lazy val target =
      server.server.buildTargets.inverseSources(server.toPath(path)).get
    def isCompiled: Boolean =
      server.server.compilations.wasCompiledOnCurrentConnection(target)
    def waitForReset(retries: Int): Future[Unit] =
      if (!isCompiled || retries == 0) Future.unit
      else server.waitFor(100).flatMap(_ => waitForReset(retries - 1))
    for {
      _ <- initialize(
        """
          |/src/com/App.scala
          |object App
        """.stripMargin
      )
      _ <- server.didOpen(path)
      _ = assert(isCompiled)
      // make sure nothing is compiled right after reconnecting
      _ <- server.didClose(path)
      _ = server.fullServer.setFocusedDocument(None)
      _ = server.server.focusedDocumentBuildTarget.set(null)
      // kills the server process without an explicit disconnect,
      // so the connection is reestablished automatically
      _ = server.server.bspSession.get.cancel()
      _ <- waitForReset(retries = 300)
      _ = assert(!isCompiled)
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
          Messages.BspSwitch.message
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

  test("definition-without-dependency-modules") {
    cleanWorkspace()
    Bill.installWorkspace(workspace)
    for {
      _ <- initialize(
        """|/src/com/App.scala
           |object App {
           |  val list: List[Int] = List(1, 2, 3)
           |}
           |""".stripMargin
      )
      _ <- server.didOpen("src/com/App.scala")
      _ = assertNoDiff(client.workspaceDiagnostics, "")
      locations <- server.definition(
        "src/com/App.scala",
        """|object App {
           |  val list: Li@@st[Int] = List(1, 2, 3)
           |}
           |""".stripMargin,
        workspace,
      )
      _ = assert(
        locations.nonEmpty,
        "Expected definition location for List but got none. " +
          "This tests the fallback to classpath jars when dependency modules are empty.",
      )
      uri = locations.head.getUri()
      _ = assert(
        uri.contains("scala-library"),
        s"Expected definition to be in scala-library, but got: $uri",
      )
    } yield ()
  }

  test("definition-with-empty-dependency-module-lists") {
    cleanWorkspace()
    Bill.installWorkspace(workspace)
    for {
      _ <- initialize(
        """|/src/com/App.scala
           |object App {
           |  val list: List[Int] = List(1, 2, 3)
           |}
           |/bill-empty-dependency-module-lists
           |true
           |""".stripMargin
      )
      _ <- server.didOpen("src/com/App.scala")
      _ = assertNoDiff(client.workspaceDiagnostics, "")
      locations <- server.definition(
        "src/com/App.scala",
        """|object App {
           |  val list: Li@@st[Int] = List(1, 2, 3)
           |}
           |""".stripMargin,
        workspace,
      )
      _ = assert(
        locations.nonEmpty,
        "Expected definition location for List but got none. " +
          "This tests classpath jar fallback when DependencyModulesResult " +
          "has items but empty module lists.",
      )
      uri = locations.head.getUri()
      _ = assert(
        uri.contains("scala-library"),
        s"Expected definition to be in scala-library, but got: $uri",
      )
    } yield ()
  }
}
