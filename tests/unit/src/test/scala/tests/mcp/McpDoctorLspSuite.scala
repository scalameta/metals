package tests.mcp

import scala.meta.internal.metals.BuildInfo as V

import tests.BaseLspSuite

/**
 * Runs the `doctor` MCP tool against whole workspaces, from the build server
 * to the printed text, for the situations a user needs help with.
 */
class McpDoctorLspSuite extends BaseLspSuite("mcp-doctor") with McpTestUtils {

  private val source = "a/src/main/scala/com/example/Hello.scala"
  private val other = "b/src/main/scala/com/example/Other.scala"

  // Replaces what depends on the machine, the Metals version or the build
  // tool versions
  private def stable(out: String): String =
    out.linesIterator
      .filterNot(line =>
        line.startsWith("Workspace folder:") ||
          line.startsWith("Metals ") ||
          line.startsWith("Java used by the project:")
      )
      .mkString("\n")
      .replace(workspace.toString, "<workspace>")
      .replaceAll("\\bv\\d+\\.\\d+\\.\\d+\\S*?(?=[,.]?(\\s|$))", "vX")
      .replaceAll("(minimum|recommended) \\d+\\.\\d+\\.\\d+", "$1 X")
      .replaceAll("_[0-9a-f]{10}", "_<hash>")

  private val bloopSetup =
    """|## Environment
       |Build server: Build server currently being used is Bloop vX.
       |Build server responsive: yes
       |
       |## Build setup
       |No build tool detected by Metals, the build comes from the connected build server
       |Bloop: vX, minimum supported vX
       |Build server connection: Bloop vX, connected
       |Reference index (MBT): 0 of at most 2147483647 semanticdb documents in memory, disk cache disabled
       |""".stripMargin

  test("healthy-build-has-no-problems") {
    cleanWorkspace()
    for {
      _ <- initialize(
        s"""
           |/metals.json
           |{"a": {}}
           |/$source
           |package com.example
           |
           |object Hello { def main(args: Array[String]): Unit = println("Hello") }
           |""".stripMargin
      )
      _ <- server.didOpen(source)
      client <- startMcpServer()
      out <- client.doctor()
      _ = assertNoDiff(
        stable(out),
        bloopSetup + """|
                        |## Healthy build targets (1)
                        |- a
                        |""".stripMargin,
      )
      _ <- client.shutdown()
    } yield ()
  }

  test("broken-build-points-to-the-failing-module") {
    cleanWorkspace()
    for {
      _ <- initialize(
        s"""
           |/metals.json
           |{"a": {}}
           |/$source
           |package com.example
           |
           |object Hello { val x: Int = "not an int" }
           |""".stripMargin
      )
      _ <- server.didOpen(source)
      _ <- server.didSave(source)
      _ = assert(client.workspaceDiagnostics.nonEmpty, "expected an error")
      client <- startMcpServer()
      out <- client.doctor()
      _ = assertNoDiff(
        stable(out),
        bloopSetup + s"""|
                         |## Build targets with problems (1)
                         |### a (Scala ${V.scala213}, scala, file://<workspace>/a/)
                         |  Compilation fails
                         |""".stripMargin,
      )
      _ <- client.shutdown()
    } yield ()
  }

  test("unsupported-scala-version-is-reported") {
    cleanWorkspace()
    for {
      _ <- initialize(
        s"""
           |/metals.json
           |{"a": {"scalaVersion": "2.11.12"}}
           |/$source
           |package com.example
           |
           |object Hello { def main(args: Array[String]): Unit = println("Hello") }
           |""".stripMargin
      )
      _ <- server.didOpen(source)
      client <- startMcpServer()
      out <- client.doctor()
      _ = assertNoDiff(
        stable(out),
        bloopSetup + s"""|
                         |## Build targets with problems (1)
                         |### a (Scala 2.11.12, scala, file://<workspace>/a/)
                         |  Recommendation: Support for Scala 2.11.12 is no longer being updated or fixed, it's recommended to update to at least ${V.scala212}.
                         |""".stripMargin,
      )
      _ <- client.shutdown()
    } yield ()
  }

  test("only-the-failing-module-is-listed-with-problems") {
    cleanWorkspace()
    for {
      _ <- initialize(
        s"""
           |/metals.json
           |{"a": {}, "b": {}}
           |/$source
           |package com.example
           |
           |object Hello { val x: Int = "not an int" }
           |/b/src/main/scala/com/example/Other.scala
           |package com.example
           |
           |object Other { val y: Int = 1 }
           |""".stripMargin
      )
      _ <- server.didOpen(source)
      _ <- server.didSave(source)
      _ <- server.didOpen(other)
      _ <- server.didSave(other)
      client <- startMcpServer()
      out <- client.doctor()
      _ = assertNoDiff(
        stable(out),
        bloopSetup + s"""|
                         |## Build targets with problems (1)
                         |### a (Scala ${V.scala213}, scala, file://<workspace>/a/)
                         |  Compilation fails
                         |
                         |## Healthy build targets (1)
                         |- b
                         |""".stripMargin,
      )
      onlyB <- client.doctor(target = Some("b"))
      _ = assertNoDiff(
        stable(onlyB),
        bloopSetup + s"""|
                         |## Build targets matching 'b' (1)
                         |### b (Scala ${V.scala213}, scala, file://<workspace>/b/)
                         |""".stripMargin,
      )
      _ <- client.shutdown()
    } yield ()
  }

  test("workspace-without-a-build-file-is-built-by-scala-cli") {
    cleanWorkspace()
    for {
      _ <- initialize(
        s"""
           |/$source
           |package com.example
           |
           |object Hello { def main(args: Array[String]): Unit = println("Hello") }
           |""".stripMargin,
        expectError = true,
      )
      _ <- server.didOpen(source)
      client <- startMcpServer()
      out <- client.doctor()
      _ = assertNoDiff(
        stable(out),
        """|## Environment
           |Build server: Build server currently being used is scala-cli vX.
           |Build server responsive: yes
           |Build tool: Build definition is coming from scala-cli.
           |
           |## Build setup
           |Detected build tools:
           |- scala-cli (minimum X, recommended X), root <workspace>
           |Last import: Installed, just now; build files unchanged since then
           |Build server connection: scala-cli vX, connected
           |Reference index (MBT): 0 of at most 2147483647 semanticdb documents in memory, disk cache disabled
           |
           |## Healthy build targets (2)
           |- workspace-without-a-build-file-is-built-by-scala-cli_<hash>
           |- workspace-without-a-build-file-is-built-by-scala-cli_<hash>-test
           |""".stripMargin,
      )
      _ <- client.shutdown()
    } yield ()
  }
}
