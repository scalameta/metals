package tests

class CurrentProjectCompileLspSuite extends BaseLspSuite("current-project") {
  test("basic") {
    for {
      _ <- initialize(
        """
          |/metals.json
          |{
          |  "a": { },
          |  "b": { "dependsOn": ["a"] }
          |}
          |/a/src/main/scala/a/A.scala
          |object A {}
          |/b/src/main/scala/b/B.scala
          |object B {
          |  val n: String = 42
          |}
        """.stripMargin
      )
      _ <- server.didOpen("a/src/main/scala/a/A.scala")
      // Assert that we don't trigger compilation in "b" even if it depends on "a".
      _ = assertNoDiff(client.workspaceDiagnostics, "")
    } yield ()
  }

  test("kotlin-save") {
    cleanWorkspace()
    for {
      _ <- initialize(
        """
          |/metals.json
          |{
          |  "a": { }
          |}
          |/a/src/main/scala/a/A.scala
          |object A {
          |  val n: String = 42
          |}
          |/a/src/main/scala/a/B.kt
          |class B
        """.stripMargin
      )
      _ = assertNoDiff(client.workspaceDiagnostics, "")
      // Saving a Kotlin file compiles its build target.
      _ <- server.didSave("a/src/main/scala/a/B.kt")
      _ = assertNoDiff(
        client.workspaceDiagnostics,
        """|a/src/main/scala/a/A.scala:2:19: error: type mismatch;
           | found   : Int(42)
           | required: String
           |  val n: String = 42
           |                  ^^
           |""".stripMargin,
      )
    } yield ()
  }
}
