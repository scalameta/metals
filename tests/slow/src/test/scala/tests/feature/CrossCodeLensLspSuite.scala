package tests.feature

import scala.meta.internal.metals.{BuildInfo => V}

import tests.BaseCodeLensLspSuite

abstract class BaseCrossCodeLensLspSuite(scala3Version: String)
    extends BaseCodeLensLspSuite(s"cross-code-lens-$scala3Version") {

  check("main-method-scala3", scalaVersion = Some(scala3Version))(
    """|package foo
       |
       |<<run>><<debug>>
       |@main def mainMethod(): Unit = {
       |  println("Hello world!")
       |}
       |""".stripMargin
  )

  test("no-stale-run-debug") {
    cleanWorkspace()
    for {
      _ <- initialize(
        s"""|/metals.json
            |{
            |  "a": {
            |    "scalaVersion": "${scala3Version}"
            |  }
            |}
            |/a/src/main/scala/a/A.scala
            |package a
            |@main
            |def mainMethod(): Unit = {
            |  println("Hello world!")
            |}
            |
            |object Main {
            |  def main(args: Array[String]): Unit = 
            |    println("Hello again!")
            |}
            |""".stripMargin
      )
      _ <- server.didOpen("a/src/main/scala/a/A.scala")
      _ <- assertCodeLenses(
        "a/src/main/scala/a/A.scala",
        """|package a
           |<<run>><<debug>>
           |@main
           |def mainMethod(): Unit = {
           |  println("Hello world!")
           |}
           |
           |<<run>><<debug>>
           |object Main {
           |  def main(args: Array[String]): Unit = 
           |    println("Hello again!")
           |}
           |""".stripMargin,
      )
      _ <- server.didChange("a/src/main/scala/a/A.scala") { _ =>
        s"""|package a
            |
            |def mainMethod(): Unit = {
            |  println("Hello world!")
            |}
            |
            |object Main {
            |  def main(args: Array[String]): Unit = 
            |    println("Hello again!")
            |}
            |""".stripMargin
      }
      _ <- assertCodeLenses(
        "a/src/main/scala/a/A.scala",
        """|package a
           |
           |def mainMethod(): Unit = {
           |  println("Hello world!")
           |}
           |
           |<<run>><<debug>>
           |object Main {
           |  def main(args: Array[String]): Unit = 
           |    println("Hello again!")
           |}
           |""".stripMargin,
      )
      _ <- server.didChange("a/src/main/scala/a/A.scala") { _ =>
        s"""|package a
            |
            |@main
            |def mainMethod(): Unit = {
            |  println("Hello world!")
            |}
            |
            |//object Main {
            |//  def main(args: Array[String]): Unit = 
            |//    println("Hello again!")
            |//}
            |""".stripMargin
      }
      _ <- assertCodeLenses(
        "a/src/main/scala/a/A.scala",
        """|package a
           |
           |<<run>><<debug>>
           |@main
           |def mainMethod(): Unit = {
           |  println("Hello world!")
           |}
           |
           |//object Main {
           |//  def main(args: Array[String]): Unit = 
           |//    println("Hello again!")
           |//}
           |""".stripMargin,
      )
    } yield ()
  }

}

class CrossCodeLensLspSuite extends BaseCrossCodeLensLspSuite(V.scala3)

class CrossCodeLensLsp39Suite extends BaseCrossCodeLensLspSuite(V.scalaLTS39)
