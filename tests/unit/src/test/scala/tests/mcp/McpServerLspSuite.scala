package tests.mcp

import scala.concurrent.Await
import scala.concurrent.Future
import scala.concurrent.Promise
import scala.concurrent.duration.*

import scala.meta.internal.metals.TaskProgress
import scala.meta.internal.metals.mcp.CursorEditor
import scala.meta.internal.metals.mcp.McpConfig
import scala.meta.internal.metals.mcp.McpMessages
import scala.meta.internal.metals.mcp.MetalsMcpServer
import scala.meta.internal.metals.mcp.NoClient

import munit.Location
import tests.BaseLspSuite

class McpServerLspSuite extends BaseLspSuite("mcp-server") with McpTestUtils {

  // get a new random port that is not in use
  val portToUse: Int = {
    val socket = new java.net.ServerSocket(0)
    val port = socket.getLocalPort()
    socket.close()
    port
  }

  test("find-dep") {
    cleanWorkspace()
    for {
      _ <- initialize(
        s"""
           |/metals.json
           |{"a": {}}
           |/.metals/mcp.json
           |{
           |  "servers": {
           |    "root-metals": {
           |      "url": "http://localhost:${portToUse}${MetalsMcpServer.mcpEndpoint}"
           |    }
           |  }
           |}
           |/a/src/main/scala/com/example/Hello.scala
           |package com.example
           |
           |object Hello { def main(args: Array[String]): Unit = println("Hello") }
           |""".stripMargin
      )
      _ <- server.didOpen("a/src/main/scala/com/example/Hello.scala")
      client <- startMcpServer()
      _ = assertEquals(client.port, portToUse)
      result <- client.findDep("org.scala-lan")
      _ = assertNoDiff(
        result.mkString("\n"),
        McpMessages.FindDep.dependencyReturnMessage(
          "organization",
          Seq("org.scala-lang", "org.scala-lang-osgi"),
        ),
      )
      resultName <- client.findDep("org.scala-lang", Some("scala-librar"))
      _ = assertNoDiff(
        resultName.mkString("\n"),
        McpMessages.FindDep.dependencyReturnMessage(
          "name",
          Seq("scala-library", "scala-library-all"),
        ),
      )
      resultNameVersion <- client.findDep(
        "org.scalameta",
        Some("parsers"),
        Some("4.10."),
      )
      _ = assertNoDiff(
        resultNameVersion.mkString("\n"),
        McpMessages.FindDep
          .versionMessage(Some("4.10.2")),
      )
      resultDevBuilds <- client.findDep(
        "co.fs2",
        Some("fs2-core"),
        Some("3.2"),
      )
      devBuildMessage = resultDevBuilds.mkString("\n")
      _ = assert(
        devBuildMessage.startsWith("Latest stable version found: 3.2.14\n")
      )
      _ = assert(devBuildMessage.contains("Development/pre-release matches: "))
      resultPlatformSuffix <- client.findDep(
        "com.google.guava",
        Some("guava"),
        Some("33.0"),
      )
      _ = assertNoDiff(
        resultPlatformSuffix.mkString("\n"),
        McpMessages.FindDep.versionMessage(Some("33.0.0-android")),
      )
      resultSbtPlugin <- client.findDep(
        "org.scalaxb",
        Some("sbt-scalaxb"),
        Some("1.11."),
      )
      _ = assertNoDiff(
        resultSbtPlugin.mkString("\n"),
        McpMessages.FindDep.versionMessage(Some("1.11.1")),
      )
      _ <- client.shutdown()
    } yield ()
  }

  test("doctor") {
    cleanWorkspace()
    for {
      _ <- initialize(
        s"""
           |/metals.json
           |{"a": {}, "b": {}}
           |/a/src/main/scala/com/example/Hello.scala
           |package com.example
           |
           |object Hello { def main(args: Array[String]): Unit = println("Hello") }
           |""".stripMargin
      )
      _ <- server.didOpen("a/src/main/scala/com/example/Hello.scala")
      client <- startMcpServer()
      all <- client.doctor()
      _ = assert(all.contains("## Environment"), all)
      _ = assert(all.contains("Build server: "), all)
      _ = assert(all.contains("Metals "), all)
      _ = assert(all.contains("## Build setup"), all)
      _ = assert(all.contains("Build server connection: Bloop"), all)
      _ = assert(Seq("### a (", "\n- a").exists(all.contains), all)
      _ = assert(Seq("### b (", "\n- b").exists(all.contains), all)
      onlyB <- client.doctor(target = Some("b"), includeHealthy = Some(false))
      _ = assert(onlyB.contains("Build targets matching 'b' (1)"), onlyB)
      _ = assert(onlyB.contains("### b ("), onlyB)
      _ = assert(!onlyB.contains("### a ("), onlyB)
      _ = assert(!onlyB.contains("Healthy build targets"), onlyB)
      _ <- client.shutdown()
    } yield ()
  }

  test("list-modules") {
    cleanWorkspace()
    for {
      _ <- initialize(
        s"""
           |/metals.json
           |{"a": {}}
           |/a/src/main/scala/com/example/Hello.scala
           |package com.example
           |
           |object Hello { def main(args: Array[String]): Unit = println("Hello") }
           |""".stripMargin
      )
      _ <- server.didOpen("a/src/main/scala/com/example/Hello.scala")
      client <- startMcpServer()
      modules <- client.listModules()
      _ = assertNoDiff(
        modules,
        """|Available modules (build targets):
           |- a
           |""".stripMargin,
      )
      _ <- client.shutdown()
    } yield ()
  }

  test("glob-search-no-build-tool") {
    cleanWorkspace()
    for {
      // No `.scala` files, otherwise Metals sets up scala-cli.
      _ <- initialize(
        """|/src/Hello.java
           |class Hello {}
           |""".stripMargin,
        expectError = true,
      )
      client <- startMcpServer()
      result <- client.globSearch("Hello")
      _ = assertNoDiff(
        result,
        "No build imported yet. Run `import-build` first.",
      )
      _ <- client.shutdown()
    } yield ()
  }

  test("glob-search-waits-for-import") {
    cleanWorkspace()
    val releaseImport = Promise[Unit]()
    for {
      _ <- initialize(
        """|/src/Hello.java
           |class Hello {}
           |""".stripMargin,
        expectError = true,
      )
      client <- startMcpServer()
      // Holds a connect request open before the first index completes.
      _ = server.headServer.connectionProvider.index(
        () => Await.result(releaseImport.future, 30.seconds),
        TaskProgress.empty,
      )
      searchResult = client.globSearchWithProgress("Hello", "progress-token")
      firstEvent <- Future.firstCompletedOf(
        List(
          client.firstProgressNotification.map(Some(_)),
          searchResult.map(_ => None),
        )
      )
      _ = releaseImport.success(())
      result <- searchResult
      progress = firstEvent.getOrElse(
        fail("Expected a progress ping before the tool result")
      )
      _ = assertEquals(progress.progressToken(), "progress-token": Object)
      _ = assertNoDiff(
        progress.message(),
        "Waiting for build import to finish (0s)",
      )
      _ = assertNoDiff(result, "No symbols found.")
      _ <- client.shutdown()
    } yield ()
  }

  test("glob-search-waits-for-first-connect") {
    cleanWorkspace()
    val firstConnect = Promise[Unit]()
    for {
      _ <- initialize(
        """|/src/Hello.java
           |class Hello {}
           |""".stripMargin,
        expectError = true,
      )
      client <- startMcpServer()
      // Startup state: first connect pending, no connect request queued yet.
      _ = server.headServer.connectionProvider.buildServerPromise = firstConnect
      searchResult = client.globSearchWithProgress("Hello", "progress-token")
      firstEvent <- Future.firstCompletedOf(
        List(
          client.firstProgressNotification.map(Some(_)),
          searchResult.map(_ => None),
        )
      )
      _ = assert(
        firstEvent.isDefined,
        "Expected a progress ping before the tool result",
      )
      _ <- server.headServer.connectionProvider
        .index(() => (), TaskProgress.empty)
      _ = firstConnect.success(())
      result <- searchResult
      _ = assertNoDiff(result, "No symbols found.")
      _ <- client.shutdown()
    } yield ()
  }

  test("compile-full-waits-for-import") {
    cleanWorkspace()
    val releaseImport = Promise[Unit]()
    for {
      _ <- initialize(
        """|/src/Hello.java
           |class Hello {}
           |""".stripMargin,
        expectError = true,
      )
      client <- startMcpServer()
      _ = server.headServer.connectionProvider.index(
        () => Await.result(releaseImport.future, 30.seconds),
        TaskProgress.empty,
      )
      compileResult = client.compileFullWithProgress("progress-token")
      firstEvent <- Future.firstCompletedOf(
        List(
          client.firstProgressNotification.map(Some(_)),
          compileResult.map(_ => None),
        )
      )
      _ = releaseImport.success(())
      result <- compileResult
      _ = assert(
        firstEvent.isDefined,
        "Expected a progress ping before the tool result",
      )
      _ = assertNoDiff(
        result,
        "Error: no modules found, try running `import-build`.",
      )
      _ <- client.shutdown()
    } yield ()
  }

  def checkScalafixRule(
      testName: String,
      input: String,
      expectedMessage: String,
      expectedRules: String,
      ruleName: String,
      reverseRule: Option[String => String] = None,
  )(using Location): Unit = {
    test(testName) {
      cleanWorkspace()
      val initial =
        """|package com.example
           |
           |object Hello { 
           |  val str = "John"
           |  def main(args: Array[String]): Unit = println(str)
           |}
           |""".stripMargin
      val expectedResult =
        """|package com.example
           |
           |object Hello { 
           |  val str = "Johnatan"
           |  def main(args: Array[String]): Unit = println(str)
           |}
           |""".stripMargin
      for {
        _ <- initialize(
          s"""
             |/metals.json
             |{"a": {}}
             |/a/src/main/scala/com/example/Hello.scala
             |$initial
             |""".stripMargin
        )
        _ <- server.didOpen("a/src/main/scala/com/example/Hello.scala")
        client <- startMcpServer()
        result <- client.generateScalafixRule(
          input,
          "Replaces John with Johnatan",
        )
        _ = assertNoDiff(
          result,
          expectedMessage,
        )
        _ = assertNoDiff(
          server.buffers
            .get(workspace.resolve("a/src/main/scala/com/example/Hello.scala"))
            .get,
          expectedResult,
        )
        // Test listing scalafix rules after creating one
        rules <- client.listScalafixRules()
        _ = assertNoDiff(
          rules,
          expectedRules,
        )
        _ <- server.didChange("a/src/main/scala/com/example/Hello.scala") {
          _.replace("Johnatan", "John")
        }
        _ <- server.didSave("a/src/main/scala/com/example/Hello.scala")
        _ = assertNoDiff(
          server.buffers
            .get(workspace.resolve("a/src/main/scala/com/example/Hello.scala"))
            .get,
          initial,
        )
        _ <- client.runScalafixRule(ruleName)
        _ = assertNoDiff(
          server.buffers
            .get(workspace.resolve("a/src/main/scala/com/example/Hello.scala"))
            .get,
          expectedResult,
        )
        _ <- reverseRule match {
          case Some(function) =>
            for {
              _ <- client.generateScalafixRule(
                function(input),
                "Replaces John with Johnatan",
              )
              _ = assertNoDiff(
                server.buffers
                  .get(
                    workspace.resolve(
                      "a/src/main/scala/com/example/Hello.scala"
                    )
                  )
                  .get,
                initial,
              )
            } yield ()
          case None => Future.successful(())
        }

        _ <- client.shutdown()
      } yield ()
    }
  }

  checkScalafixRule(
    "replace-john-with-johnatan-simple",
    """|
       |package fix
       |
       |import scalafix.v1._
       |import scala.meta._
       |
       |class ReplaceJohnWithJohnatan extends SemanticRule("ReplaceJohnWithJohnatan") {
       |  override def fix(implicit doc: SemanticDocument): Patch = {
       |    doc.tree.collect {
       |      case lit @ Lit.String(value) if value.contains("John") =>
       |        val newValue = value.replace("John", "\"Johnatan\"")
       |        Patch.replaceTree(lit, newValue)
       |    }.asPatch
       |  }
       |}
       |
       |""".stripMargin,
    """|Created and ran Scalafix rule ReplaceJohnWithJohnatan successfully
       |""".stripMargin,
    """|Available scalafix rules:
       |- ExplicitResultTypes: Inserts type annotations for inferred public members.
       |- OrganizeImports: Organize import statements, used for source.organizeImports code action
       |- ProcedureSyntax: Replaces deprecated Scala 2.x procedure syntax with explicit ': Unit ='
       |- RedundantSyntax: Removes redundant syntax such as `final` modifiers on an object
       |- RemoveUnused: Removes unused imports and terms that reported by the compiler under -Wunused
       |- ReplaceJohnWithJohnatan: Replaces John with Johnatan
       |""".stripMargin,
    "ReplaceJohnWithJohnatan",
    Some(input =>
      input.replace(
        "val newValue = value.replace(\"John\", \"\\\"Johnatan\\\"\")",
        "val newValue = value.replace(\"Johnatan\", \"\\\"John\\\"\")",
      )
    ),
  )

  checkScalafixRule(
    "replace-john-with-johnatan-mismatch",
    """|
       |package fix
       |
       |import scalafix.v1._
       |import scala.meta._
       |
       |class ReplacerClass extends SemanticRule("Replacer") {
       |  override def fix(implicit doc: SemanticDocument): Patch = {
       |    doc.tree.collect {
       |      case lit @ Lit.String(value) if value.contains("John") =>
       |        val newValue = value.replace("John", "\"Johnatan\"")
       |        Patch.replaceTree(lit, newValue)
       |    }.asPatch
       |  }
       |}
       |
       |""".stripMargin,
    """|Created and ran Scalafix rule Replacer successfully
       |""".stripMargin,
    """|Available scalafix rules:
       |- ExplicitResultTypes: Inserts type annotations for inferred public members.
       |- OrganizeImports: Organize import statements, used for source.organizeImports code action
       |- ProcedureSyntax: Replaces deprecated Scala 2.x procedure syntax with explicit ': Unit ='
       |- RedundantSyntax: Removes redundant syntax such as `final` modifiers on an object
       |- RemoveUnused: Removes unused imports and terms that reported by the compiler under -Wunused
       |- Replacer: Replaces John with Johnatan
       |""".stripMargin,
    "Replacer",
  )

  test("list-scalafix-rules") {
    cleanWorkspace()
    for {
      _ <- initialize(
        s"""
           |/metals.json
           |{"a": {}}
           |/a/src/main/scala/com/example/Hello.scala
           |package com.example
           |
           |object Hello { def main(args: Array[String]): Unit = println("Hello") }
           |""".stripMargin
      )
      _ <- server.didOpen("a/src/main/scala/com/example/Hello.scala")
      client <- startMcpServer()
      // Test with no rules present
      noRulesResult <- client.listScalafixRules()
      _ = assertNoDiff(
        noRulesResult,
        """|Available scalafix rules:
           |- ExplicitResultTypes: Inserts type annotations for inferred public members.
           |- OrganizeImports: Organize import statements, used for source.organizeImports code action
           |- ProcedureSyntax: Replaces deprecated Scala 2.x procedure syntax with explicit ': Unit ='
           |- RedundantSyntax: Removes redundant syntax such as `final` modifiers on an object
           |- RemoveUnused: Removes unused imports and terms that reported by the compiler under -Wunused
           |""".stripMargin,
      )
      _ <- client.shutdown()
    } yield ()
  }

  test("generate-scalafix-rule-error") {
    import scala.meta.*
    cleanWorkspace()
    val sampleCode = "a.filter(x => x > 10).map(x => x + 1)"
    for {
      _ <- initialize(
        s"""
           |/metals.json
           |{"a": {}}
           |/a/src/main/scala/com/example/Hello.scala
           |package com.example
           |
           |object Hello { def main(args: Array[String]): Unit = println("Hello") }
           |""".stripMargin
      )
      _ <- server.didOpen("a/src/main/scala/com/example/Hello.scala")
      client <- startMcpServer()
      // Test with no rules present
      result <- client.generateScalafixRule(
        """|
           |package fix
           |
           |import scalafix.v1._
           |import scala.meta._
           |
           |class ReplaceJohnWithJohnatan extends SemanticRule("ReplaceJohnWithJohnatan") {
           |  override def fix(implicit doc: SemanticDocument): Patch = {
           |    doc.tree.collect {
           |      case lit @ Lit.String(value) if value.contains("Doesn't exist") =>
           |        val newValue = value.replace("John", "\"Johnatan\"")
           |        Patch.replaceTree(lit, newValue)
           |    }.asPatch
           |  }
           |}
           |
           |""".stripMargin,
        "Converts John to Johnatan",
        Some(sampleCode),
      )
      path = RelativePath("a/src/main/scala/com/example/Hello.scala")
      _ = assertNoDiff(
        result,
        s"""|Error: No changes were made for rule ReplaceJohnWithJohnatan
            |Files tried:
            |$path
            |Sample code structure: ${sampleCode.parse[Stat].get.structure}
            |""".stripMargin,
      )
      _ <- client.shutdown()
    } yield ()
  }

  test("typed-glob-search-valid") {
    cleanWorkspace()
    for {
      _ <- initialize(
        s"""
           |/metals.json
           |{"a": {}}
           |/a/src/main/scala/com/example/Hello.scala
           |package com.example
           |
           |object Hello { def main(args: Array[String]): Unit = println("Hello") }
           |""".stripMargin
      )
      _ <- server.didOpen("a/src/main/scala/com/example/Hello.scala")
      client <- startMcpServer()
      result <- client.typedGlobSearch("Hello", List("class", "object"))
      _ = assert(
        result.contains("com.example.Hello"),
        s"Expected to find Hello object, got: $result",
      )
      _ <- client.shutdown()
    } yield ()
  }

  test("typed-glob-search-invalid-symbol-types") {
    cleanWorkspace()
    for {
      _ <- initialize(
        s"""
           |/metals.json
           |{"a": {}}
           |/a/src/main/scala/com/example/Hello.scala
           |package com.example
           |
           |object Hello { def main(args: Array[String]): Unit = println("Hello") }
           |""".stripMargin
      )
      _ <- server.didOpen("a/src/main/scala/com/example/Hello.scala")
      client <- startMcpServer()
      result <- client.typedGlobSearch(
        "Hello",
        List("invalid_type", "another_invalid"),
      )
      expectedError =
        "Tool (typed-glob-search) input validation failed: Validation failed: JSON schema validation errors: " +
          """[/symbolType/0: does not have a value in the enumeration ["package", "class", "object", "function", "method", "trait"], """ +
          """/symbolType/1: does not have a value in the enumeration ["package", "class", "object", "function", "method", "trait"]]"""
      _ = assertNoDiff(result, expectedError)
      _ <- client.shutdown()
    } yield ()
  }

  test("typed-glob-search-string-array-format") {
    cleanWorkspace()
    for {
      _ <- initialize(
        s"""
           |/metals.json
           |{"a": {}}
           |/a/src/main/scala/com/example/Hello.scala
           |package com.example
           |
           |object Hello { def main(args: Array[String]): Unit = println("Hello") }
           |""".stripMargin
      )
      _ <- server.didOpen("a/src/main/scala/com/example/Hello.scala")
      client <- startMcpServer()
      result <- client.typedGlobSearch("Hello", List("class", "object"))
      _ = assert(
        result.contains("com.example.Hello"),
        s"Expected to find Hello object, got: $result",
      )
      _ <- client.shutdown()
    } yield ()
  }

  test("typed-glob-search-invalid-string-array") {
    cleanWorkspace()
    for {
      _ <- initialize(
        s"""
           |/metals.json
           |{"a": {}}
           |/a/src/main/scala/com/example/Hello.scala
           |package com.example
           |
           |object Hello { def main(args: Array[String]): Unit = println("Hello") }
           |""".stripMargin
      )
      _ <- server.didOpen("a/src/main/scala/com/example/Hello.scala")
      client <- startMcpServer()
      result <- client.typedGlobSearch("Hello", """invalid_json""")
      _ = assertNoDiff(
        result,
        """|Tool (typed-glob-search) input validation failed: Validation failed: JSON schema validation errors: [/symbolType: string found, array expected]
           |""".stripMargin,
      )
      _ <- client.shutdown()
    } yield ()
  }

  override def afterEach(context: AfterEach): Unit = {
    super.afterEach(context)
    assertEquals(
      McpConfig.readPort(
        server.server.folder,
        server.server.getVisibleName,
        CursorEditor,
      ),
      None,
    )
    assert(
      McpConfig
        .readPort(server.server.folder, server.server.getVisibleName, NoClient)
        .isDefined,
      "MCP server port should be defined in the default location",
    )
  }

}
