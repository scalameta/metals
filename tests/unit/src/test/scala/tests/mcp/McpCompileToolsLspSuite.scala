package tests.mcp

import java.nio.file.Paths
import java.util.{Map => JMap}

import scala.concurrent.Future

import io.modelcontextprotocol.spec.McpSchema.CallToolRequest
import io.modelcontextprotocol.spec.McpSchema.TextContent
import tests.BaseLspSuite

class McpCompileToolsLspSuite
    extends BaseLspSuite("mcp-compile-tools")
    with McpTestUtils {

  private def checkCompileFile(
      client: TestMcpClient,
      path: String,
      successful: Option[Boolean],
  ): Future[String] =
    client
      .callTool(
        new CallToolRequest("compile-file", JMap.of("fileInFocus", path))
      )
      .map { result =>
        assertEquals(result.isError.booleanValue, successful.isEmpty)
        assertEquals(
          Option(result.structuredContent),
          successful.map(value => JMap.of("successful", Boolean.box(value))),
        )
        result.content.get(0).asInstanceOf[TextContent].text
      }

  test("compile-file") {
    cleanWorkspace()
    val path = "a/src/main/scala/com/example/Hello.scala"
    val sibling = "a/src/main/scala/com/example/Sibling.scala"
    for {
      _ <- initialize(
        s"""
           |/metals.json
           |{"a": {}}
           |/$sibling
           |package com.example
           |object Sibling
           |/$path
           |package com.example
           |
           |object Hello {
           |  def main(args: Array[String]): Unit = {
           |    val x: String = 42 // Type mismatch error
           |    println(x)
           |  }
           |}
           |""".stripMargin
      )
      _ <- server.didOpen(path)
      client <- startMcpServer()
      // Test compiling file with errors
      result1 <- checkCompileFile(client, path, Some(false))
      _ = assert(result1.contains("Found errors in"), result1)
      _ = assert(result1.contains(Paths.get(path).toString), result1)
      _ = assert(result1.contains("type mismatch"), result1)
      moduleErrors <- checkCompileFile(client, sibling, Some(false))
      _ = assert(moduleErrors.contains("No issues in the file"), moduleErrors)

      // Fix the error
      _ <- server.didChange(path)(
        _.replace("val x: String = 42", "val x: Int = 42")
      )
      _ <- server.didSave(path)

      // Test compiling fixed file
      result2 <- checkCompileFile(client, path, Some(true))
      _ = assert(result2 == "Compilation successful.", result2)

      // Test compiling non-existent file
      result3 <- checkCompileFile(client, "non-existent.scala", None)
      _ = assert(result3.contains("Error: File not found"), result3)

      _ <- client.shutdown()
    } yield ()
  }

  test("compile-file-outside-build") {
    cleanWorkspace()
    for {
      _ <- initialize(
        s"""
           |/metals.json
           |{"a": {}}
           |/a/src/main/scala/com/example/Hello.scala
           |package com.example
           |object Hello
           |/Outside.scala
           |object Outside
           |""".stripMargin
      )
      client <- startMcpServer()
      result <- checkCompileFile(client, "Outside.scala", None)
      _ = assert(result.contains("no build target for"), result)
      _ = assert(result.contains("`import-build`"), result)
      _ <- client.shutdown()
    } yield ()
  }

  test("compile-module") {
    cleanWorkspace()
    for {
      _ <- initialize(
        s"""
           |/metals.json
           |{"a": {}}
           |/a/src/main/scala/com/example/Hello.scala
           |package com.example
           |
           |object Hello {
           |  def main(args: Array[String]): Unit = {
           |    val x: String = 42 // Type mismatch error
           |    println(x)
           |  }
           |}
           |""".stripMargin
      )
      _ <- server.didOpen("a/src/main/scala/com/example/Hello.scala")
      client <- startMcpServer()
      // Test compiling module with errors
      result1 <- client.compileModule("a")
      _ = assert(result1.contains("Found errors in the module"), result1)
      _ = assert(result1.contains("type mismatch"), result1)

      // Fix the error
      _ <- server.didChange("a/src/main/scala/com/example/Hello.scala")(
        _.replace("val x: String = 42", "val x: Int = 42")
      )
      _ <- server.didSave("a/src/main/scala/com/example/Hello.scala")

      // Test compiling fixed module
      result2 <- client.compileModule("a")
      _ = assert(result2 == "Compilation successful.", result2)

      // Test compiling non-existent module
      result3 <- client.compileModule("non-existent")
      _ = assert(result3.contains("Error: Module not found"), result3)

      _ <- client.shutdown()
    } yield ()
  }

  test("compile-file-with-warnings") {
    cleanWorkspace()
    for {
      _ <- initialize(
        s"""
           |/metals.json
           |{"a": {"scalacOptions": ["-Wunused"]}}
           |/a/src/main/scala/com/example/Hello.scala
           |package com.example
           |
           |object Hello {
           |  import scala.collection.mutable.Map // Unused import - will generate warning
           |  
           |  def main(args: Array[String]): Unit = {
           |    println("Hello, World!")
           |  }
           |}
           |""".stripMargin
      )
      _ <- server.didOpen("a/src/main/scala/com/example/Hello.scala")
      client <- startMcpServer()
      // Test compiling file with warnings
      result1 <- checkCompileFile(
        client,
        "a/src/main/scala/com/example/Hello.scala",
        Some(true),
      )
      _ = assertNoDiff(
        result1,
        s"""|Found warnings in ${workspace.resolve("a/src/main/scala/com/example/Hello.scala")}:
            |L4:C35-L4:C38: [Warning]
            |Unused import
            |""".stripMargin,
      )

      _ <- client.shutdown()
    } yield ()
  }

  test("compile-full-with-warnings") {
    cleanWorkspace()
    val path = Paths.get("a/src/main/scala/com/example/Hello.scala")
    for {
      _ <- initialize(
        s"""
           |/metals.json
           |{"a": {"scalacOptions": ["-Wunused"]}}
           |/a/src/main/scala/com/example/Hello.scala
           |package com.example
           |
           |object Hello {
           |  import scala.collection.mutable.Map // Unused import - will generate warning
           |  
           |  def main(args: Array[String]): Unit = {
           |    println("Hello, World!")
           |  }
           |}
           |""".stripMargin
      )
      _ <- server.didOpen("a/src/main/scala/com/example/Hello.scala")
      client <- startMcpServer()
      // Test full project compile with warnings
      result1 <- client.compileFull()
      _ = assertNoDiff(
        result1,
        s"""|Compilation successful with warnings:
            |$path L4:C35-L4:C38: [Warning]
            |Unused import
            |""".stripMargin,
      )

      _ <- client.shutdown()
    } yield ()
  }
}
