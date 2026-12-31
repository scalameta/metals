package tests

import scala.meta.internal.metals.Messages
import scala.meta.internal.metals.MetalsServerConfig
import scala.meta.internal.metals.ServerCommands
import scala.meta.internal.metals.config.UserConfiguration
import scala.meta.pc.SourcePathMode

class BuildServerConnectionLspSuite
    extends BaseLspSuite("build-server-connection") {

  override def serverConfig: MetalsServerConfig =
    super.serverConfig.copy(
      askToRestartBloop = true,
      // make sure the presentation compiler relies only on the classpath
      compilers = super.serverConfig.compilers.copy(
        sourcePathMode = SourcePathMode.DISABLED
      ),
    )

  // the presentation compiler type checks open files right after indexing
  override def userConfig: UserConfiguration =
    super.userConfig.copy(presentationCompilerDiagnostics = true)

  test("basic") {
    cleanWorkspace()
    for {
      _ <- initialize(
        """
          |/metals.json
          |{
          |  "a": { }
          |}
          |/a/src/main/scala/a/A.scala
          |package a
          |object A {
          |  val n = 42
          |}
        """.stripMargin
      )
      _ <- server.didOpen("a/src/main/scala/a/A.scala")
      _ = assertNoDiagnostics()
      _ = server.server.bspSession.get.cancel()
      _ = assertNoDiagnostics()
      _ <- server.executeCommand(ServerCommands.ConnectBuildServer)
      _ <- server.didChange("a/src/main/scala/a/A.scala")(
        _.replace("val n = 42", "val n: String = 42")
      )
      _ <- server.didSave("a/src/main/scala/a/A.scala")
      _ = assertNoDiff(
        client.workspaceDiagnostics,
        """|a/src/main/scala/a/A.scala:3:19: error: type mismatch;
           | found   : Int(42)
           | required: String
           |  val n: String = 42
           |                  ^^
           |""".stripMargin,
      )
    } yield ()
  }

  test("reconnect-noop-compile") {
    cleanWorkspace()
    val path = "a/src/main/scala/a/A.scala"
    val hoverQuery =
      """|package a
         |object A {
         |  val n = B.@@m
         |}
         |""".stripMargin
    val expectedHover =
      """|```scala
         |val m: Int
         |```
         |""".stripMargin
    for {
      _ <- initialize(
        """
          |/metals.json
          |{
          |  "a": { }
          |}
          |/a/src/main/scala/a/A.scala
          |package a
          |object A {
          |  val n = B.m
          |}
          |/a/src/main/scala/a/B.scala
          |package a
          |object B {
          |  val m = 42
          |}
        """.stripMargin
      )
      _ <- server.didOpen(path)
      _ = assertNoDiagnostics()
      _ <- server.assertHover(path, hoverQuery, expectedHover)
      _ = server.server.bspSession.get.cancel()
      // The presentation compiler for the open file is created during
      // indexing, before Bloop populates the classes directory of the new
      // connection. The following compilation is a no-op and Bloop
      // doesn't send `build/taskFinish`.
      _ <- server.executeCommand(ServerCommands.ConnectBuildServer)
      _ <- server.assertHover(path, hoverQuery, expectedHover)
    } yield ()
  }

  test("reconnect-noop-compile-on-open") {
    cleanWorkspace()
    val path = "a/src/main/scala/a/A.scala"
    val hoverQuery =
      """|package a
         |object A {
         |  val n = B.@@m
         |}
         |""".stripMargin
    val expectedHover =
      """|```scala
         |val m: Int
         |```
         |""".stripMargin
    for {
      _ <- initialize(
        """
          |/metals.json
          |{
          |  "a": { }
          |}
          |/a/src/main/scala/a/A.scala
          |package a
          |object A {
          |  val n = B.m
          |}
          |/a/src/main/scala/a/B.scala
          |package a
          |object B {
          |  val m = 42
          |}
        """.stripMargin
      )
      _ <- server.didOpen(path)
      _ = assertNoDiagnostics()
      _ <- server.didClose(path)
      // nothing is compiled right after reconnecting
      _ = server.fullServer.setFocusedDocument(None)
      _ = server.server.focusedDocumentBuildTarget.set(null)
      _ = server.server.bspSession.get.cancel()
      _ <- server.executeCommand(ServerCommands.ConnectBuildServer)
      _ = assert(server.server.compilations.previouslyCompiled.isEmpty)
      // the presentation compiler is created before Bloop populates
      // the classes directory of the new connection
      _ <- server.hover(path, hoverQuery, workspace)
      // the first compilation of the target on this connection is a no-op
      // and Bloop doesn't send `build/taskFinish`
      _ <- server.didOpen(path)
      _ <- server.assertHover(path, hoverQuery, expectedHover)
    } yield ()
  }

  test("reconnect-noop-compile-target") {
    cleanWorkspace()
    val path = "a/src/main/scala/a/A.scala"
    val hoverQuery =
      """|package a
         |object A {
         |  val n = B.@@m
         |}
         |""".stripMargin
    val expectedHover =
      """|```scala
         |val m: Int
         |```
         |""".stripMargin
    for {
      _ <- initialize(
        """
          |/metals.json
          |{
          |  "a": { }
          |}
          |/a/src/main/scala/a/A.scala
          |package a
          |object A {
          |  val n = B.m
          |}
          |/a/src/main/scala/a/B.scala
          |package a
          |object B {
          |  val m = 42
          |}
        """.stripMargin
      )
      _ <- server.didOpen(path)
      _ = assertNoDiagnostics()
      _ <- server.didClose(path)
      // nothing is compiled right after reconnecting
      _ = server.fullServer.setFocusedDocument(None)
      _ = server.server.focusedDocumentBuildTarget.set(null)
      _ <- server.executeCommand(ServerCommands.ConnectBuildServer)
      target = server.server.buildTargets
        .inverseSources(server.toPath(path))
        .get
      _ = assert(
        !server.server.compilations.wasCompiledOnCurrentConnection(target)
      )
      // the presentation compiler is created before Bloop populates
      // the classes directory of the new connection
      _ <- server.hover(path, hoverQuery, workspace)
      // the first compilation doesn't come from opening or focusing a file
      _ <- server.server.compilations.compileTarget(target)
      _ <- server.assertHover(path, hoverQuery, expectedHover)
    } yield ()
  }

  test("bloop-version-change") {
    cleanWorkspace()
    val updatedBloopVersion = "2.0.0-RC1-2-62717f42-SNAPSHOT"
    for {
      _ <- initialize(
        s"""|/metals.json
            |{"a":
            |  {}
            |}""".stripMargin
      )
      _ = assertEmpty(
        client.workspaceMessageRequests
      )
      _ <- server.didChangeConfiguration(
        s"""|{
            |  "bloopVersion": "${server.server.bspSession.map(_.version).getOrElse(scala.meta.internal.metals.BuildInfo.bloopVersion)}"
            |}
            |""".stripMargin
      )

      _ = assertEmpty(
        client.workspaceMessageRequests
      )
      _ <- server.didChangeConfiguration(
        s"""|{
            |  "bloopVersion": "$updatedBloopVersion"
            |}
            |""".stripMargin
      )
    } yield {
      assertNoDiff(
        client.workspaceMessageRequests,
        List(Messages.BloopVersionChange.params().getMessage()).mkString("\n"),
      )
    }
  }
}
