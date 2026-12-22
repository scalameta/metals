package tests.mcp

import tests.BaseLspSuite

/**
 * Runs the `doctor` MCP tool against whole workspaces, from the build server
 * to the printed text, for the situations a user needs help with.
 */
class McpDoctorLspSuite extends BaseLspSuite("mcp-doctor") with McpTestUtils {

  private val source = "a/src/main/scala/com/example/Hello.scala"
  private val other = "b/src/main/scala/com/example/Other.scala"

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
      _ = assert(out.contains("No build tool detected by Metals"), out)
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
      _ = assert(out.contains("Build targets with problems (1)"), out)
      _ = assert(out.contains("### a ("), out)
      _ = assert(!out.contains("### b ("), out)
      _ = assert(out.contains("Healthy build targets (1)"), out)
      _ = assert(out.contains("- b"), out)
      onlyB <- client.doctor(target = Some("b"))
      _ = assert(onlyB.contains("### b ("), onlyB)
      _ = assert(!onlyB.contains("compilation: ERROR"), onlyB)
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
           |""".stripMargin
      )
      client <- startMcpServer()
      out <- client.doctor()
      _ = assert(out.contains("Detected build tools:\n- scala-cli"), out)
      _ = assert(out.contains("Build server: "), out)
      _ = assert(out.contains("scala-cli"), out)
      _ = assert(!out.contains("compilation: ERROR"), out)
      _ = assert(!out.contains("best-effort"), out)
      _ <- client.shutdown()
    } yield ()
  }
}
