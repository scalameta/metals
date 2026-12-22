package tests.mcp

import tests.BaseLspSuite

/**
 * Runs the `doctor` MCP tool against whole workspaces, from the build server
 * to the printed text, for the situations a user needs help with.
 */
class McpDoctorLspSuite extends BaseLspSuite("mcp-doctor") with McpTestUtils {

  private val source = "a/src/main/scala/com/example/Hello.scala"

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
      _ = assert(out.contains("## Build setup"), out)
      _ = assert(out.contains("Healthy build targets"), out)
      _ = assert(!out.contains("Build targets with problems"), out)
      _ = assert(!out.contains("## Suggested next steps"), out)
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
      _ = assert(out.contains("Build targets with problems (1)"), out)
      _ = assert(out.contains("### a ("), out)
      _ = assert(out.contains("  - compilation: ERROR"), out)
      _ = assert(
        out.contains("Compilation fails in `a`: call `compile-module`"),
        out,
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
      _ = assert(out.contains("### a ("), out)
      _ = assert(out.contains("Scala 2.11.12"), out)
      _ = assert(out.contains("interactive features: ERROR"), out)
      _ = assert(out.contains("Recommendation:"), out)
      _ <- client.shutdown()
    } yield ()
  }
}
