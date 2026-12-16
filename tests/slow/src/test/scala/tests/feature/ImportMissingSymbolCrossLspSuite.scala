package tests.feature

import scala.meta.internal.metals.codeactions.ConvertToNamedArguments
import scala.meta.internal.metals.codeactions.CreateNewSymbol
import scala.meta.internal.metals.codeactions.ExplainDiagnostic
import scala.meta.internal.metals.codeactions.ExtractValueCodeAction
import scala.meta.internal.metals.codeactions.ImportMissingSymbol
import scala.meta.internal.metals.codeactions.ImportMissingSymbolQuickFix
import scala.meta.internal.metals.codeactions.SourceAddMissingImports
import scala.meta.internal.metals.{BuildInfo => V}

import org.eclipse.lsp4j.CodeActionKind
import tests.codeactions.BaseCodeActionLspSuite

abstract class BaseImportMissingSymbolCrossLspSuite(scala3Version: String)
    extends BaseCodeActionLspSuite(
      s"importMissingSymbol-cross-$scala3Version"
    ) {

  // Newer Scala 3 versions hint at `-explain` for missing symbols
  private val explainAction =
    if (scala3Version == V.scala3) "" else s"\n${ExplainDiagnostic.title}"

  test("scala3-import-from-deps") {
    val path = "b/src/main/scala/x/B.scala"
    for {
      _ <- initialize(
        s"""|/metals.json
            |{
            |  "a":{"scalaVersion" : "${scala3Version}"},
            |  "b":{
            |    "scalaVersion" : "${scala3Version}",
            |    "dependsOn": ["a"]
            |  }
            |}
            |/a/src/main/scala/example/A.scala
            |package example
            |trait A
            |/$path
            |package x
            |class B(a: A)
            |""".stripMargin
      )
      _ <- server.didOpen(path)
      _ <- server.assertCodeAction(
        path,
        s"""|package x
            |class B(a: <<A>>)
            |""".stripMargin,
        s"""|${ImportMissingSymbol.title("A", "example")}
            |${SourceAddMissingImports.title}
            |${CreateNewSymbol.title("A")}$explainAction""".stripMargin,
        Nil,
      )
    } yield ()
  }

  checkEdit(
    "extension-import",
    s"""|/metals.json
        |{
        |  "a":{"scalaVersion" : "${scala3Version}"},
        |  "b":{
        |    "scalaVersion" : "${scala3Version}",
        |    "dependsOn": ["a"]
        |  }
        |}
        |/a/src/main/scala/example/A.scala
        |package example
        |object IntEnrichment:
        |  extension (num: Int)
        |    def incr = num + 1
        |
        |/b/src/main/scala/x/B.scala
        |package x
        |def main =
        |  println(1.<<incr>>)
        |""".stripMargin,
    // https://github.com/scalameta/metals/issues/7998
    s"""|${ImportMissingSymbol.title("incr", "example.IntEnrichment")}
        |${CreateNewSymbol.method("incr")}$explainAction
        |${ExtractValueCodeAction.title("1.incr")}
        |${ConvertToNamedArguments.title("println(...)")}
        |""".stripMargin,
    s"""|package x
        |
        |import example.IntEnrichment.incr
        |def main =
        |  println(1.incr)
        |""".stripMargin,
    kind = List(
      ImportMissingSymbolQuickFix.kind,
      CodeActionKind.RefactorRewrite,
      CodeActionKind.RefactorExtract,
    ),
  )

  checkEdit(
    "toplevel-extension-import",
    s"""|/metals.json
        |{
        |  "a":{"scalaVersion" : "${scala3Version}"},
        |  "b":{
        |    "scalaVersion" : "${scala3Version}",
        |    "dependsOn": ["a"]
        |  }
        |}
        |/a/src/main/scala/example/A.scala
        |package example
        |
        |extension (str: String)
        |  def identity = str
        |
        |extension (num: Int)
        |  def incr = num + 1
        |
        |/b/src/main/scala/x/B.scala
        |package x
        |def main =
        |  println(1.<<incr>>)
        |""".stripMargin,
    s"""|${ImportMissingSymbol.title("incr", "example.A$package")}
        |${CreateNewSymbol.method("incr")}$explainAction
        |${ExtractValueCodeAction.title("1.incr")}
        |${ConvertToNamedArguments.title("println(...)")}
        |""".stripMargin,
    s"""|package x
        |
        |import example.incr
        |def main =
        |  println(1.incr)
        |""".stripMargin,
    kind = List(
      ImportMissingSymbolQuickFix.kind,
      CodeActionKind.RefactorRewrite,
      CodeActionKind.RefactorExtract,
    ),
  )

  checkEdit(
    "6180",
    s"""|/metals.json
        |{
        |  "a":{"scalaVersion" : "${scala3Version}"},
        |  "b":{
        |    "scalaVersion" : "${scala3Version}",
        |    "dependsOn": ["a"]
        |  }
        |}
        |/a/src/main/scala/example/Foo.scala
        |package example
        |
        |trait Foo
        |
        |/b/src/main/scala/x/B.scala
        |package x
        |case class B(
        |) extends <<F>>oo
        |""".stripMargin,
    s"""|${ImportMissingSymbol.title("Foo", "example")}
        |${CreateNewSymbol.title("Foo")}$explainAction
        |""".stripMargin,
    s"""|package x
        |
        |import example.Foo
        |case class B(
        |) extends Foo
        |""".stripMargin,
    kind = List(ImportMissingSymbolQuickFix.kind),
  )

  check(
    "scalac-explain-flag",
    """|package a
       |
       |object A {
       |  val f = <<Future>>.successful(2)
       |}
       |""".stripMargin,
    s"""|${ImportMissingSymbol.title("Future", "scala.concurrent")}
        |${SourceAddMissingImports.title}
        |${CreateNewSymbol.title("Future")}$explainAction
        |""".stripMargin,
    """|package a
       |
       |import scala.concurrent.Future
       |
       |object A {
       |  val f = Future.successful(2)
       |}
       |""".stripMargin,
    scalaVersion = scala3Version,
    scalacOptions = List("-explain"),
  )

  check(
    "i6475",
    """|package com.scalaFakePackage.test.latestCommentByItem.domain.projection.latestCommentByItemView
       |package subscriber {
       |  class CreateLatestCommentByItemSubscriber
       |}
       |package a {
       |  object O {
       |    val g: <<CreateLatestCommentByItemSubscriber>> = ???
       |  }
       |}
       |""".stripMargin,
    s"""|${ImportMissingSymbol.title("CreateLatestCommentByItemSubscriber", "com.scalaFakePackage.test.latestCommentByItem.domain.projection.latestCommentByItemView.subscriber")}
        |${CreateNewSymbol.title("CreateLatestCommentByItemSubscriber")}$explainAction""".stripMargin,
    """|package com.scalaFakePackage.test.latestCommentByItem.domain.projection.latestCommentByItemView
       |
       |import com.scalaFakePackage.test.latestCommentByItem.domain.projection.latestCommentByItemView.subscriber.CreateLatestCommentByItemSubscriber
       |package subscriber {
       |  class CreateLatestCommentByItemSubscriber
       |}
       |package a {
       |  object O {
       |    val g: CreateLatestCommentByItemSubscriber = ???
       |  }
       |}
       |""".stripMargin,
    scalaVersion = scala3Version,
    kind = List(ImportMissingSymbolQuickFix.kind),
  )

  check(
    "i6475-2",
    """|package com.randomMetalsTest.app.latestCommentByItem.domain.projection.latestCommentByItemView
       |package subscriber {
       |  class DeleteLatestCommentByItemViewOnLatestCommentByItemDeleted
       |}
       |package a {
       |  object O {
       |    val g: <<DeleteLatestCommentByItemViewOnLatestCommentByItemDeleted>> = ???
       |  }
       |}
       |""".stripMargin,
    s"""|${ImportMissingSymbol.title(
         "DeleteLatestCommentByItemViewOnLatestCommentByItemDeleted",
         "com.randomMetalsTest.app.latestCommentByItem.domain.projection.latestCommentByItemView.subscriber",
       )}
        |${CreateNewSymbol.title("DeleteLatestCommentByItemViewOnLatestCommentByItemDeleted")}$explainAction
        |""".stripMargin,
    """|package com.randomMetalsTest.app.latestCommentByItem.domain.projection.latestCommentByItemView
       |
       |import com.randomMetalsTest.app.latestCommentByItem.domain.projection.latestCommentByItemView.subscriber.DeleteLatestCommentByItemViewOnLatestCommentByItemDeleted
       |package subscriber {
       |  class DeleteLatestCommentByItemViewOnLatestCommentByItemDeleted
       |}
       |package a {
       |  object O {
       |    val g: DeleteLatestCommentByItemViewOnLatestCommentByItemDeleted = ???
       |  }
       |}
       |""".stripMargin,
    scalaVersion = scala3Version,
    kind = List(ImportMissingSymbolQuickFix.kind),
  )

  check(
    "i6732-happy",
    s"""|package example.a {
        |  private [example] object A {
        |    val foo = "foo"
        |  }
        |}
        |package example.b {
        |  object B {
        |    val bar = <<A>>.foo
        |  }
        |}
        |""".stripMargin,
    s"""|${ImportMissingSymbol.title("A", "example.a")}
        |${CreateNewSymbol.title("A")}
        |${ExplainDiagnostic.title}
        |""".stripMargin,
    s"""|import example.a.A
        |package example.a {
        |  private [example] object A {
        |    val foo = "foo"
        |  }
        |}
        |package example.b {
        |  object B {
        |    val bar = A.foo
        |  }
        |}
        |""".stripMargin,
    scalaVersion = V.latestScala3Next,
    kind = List(ImportMissingSymbolQuickFix.kind),
  )

  check(
    "i6732-negative (private)",
    s"""|package example.a {
        |  private object A {
        |    val foo = "foo"
        |  }
        |}
        |package example.b {
        |  object B {
        |    val bar = <<A>>
        |  }
        |}
        |""".stripMargin,
    "",
    s"""|package example.a {
        |  private object A {
        |    val foo = "foo"
        |  }
        |}
        |package example.b {
        |  object B {
        |    val bar = A
        |  }
        |}
        |""".stripMargin,
    expectNoDiagnostics = false,
    filterAction = _.getTitle() == ImportMissingSymbol.title("A", "example.a"),
    scalaVersion = V.latestScala3Next,
  )

  check(
    "i6732-negative (private with out of path access boundary)",
    s"""|package exampleA.a {
        |  private [exampleA] object A {
        |    val foo = "foo"
        |  }
        |}
        |val bar = <<A>>
        |""".stripMargin,
    "",
    s"""|package exampleA.a {
        |  private [exampleA] object A {
        |    val foo = "foo"
        |  }
        |}
        |val bar = A
        |""".stripMargin,
    expectNoDiagnostics = false,
    filterAction = _.getTitle() == ImportMissingSymbol.title("A", "example.a"),
    scalaVersion = V.latestScala3Next,
  )
}

class ImportMissingSymbolCrossLspSuite
    extends BaseImportMissingSymbolCrossLspSuite(V.scala3)

class ImportMissingSymbolCrossLsp39Suite
    extends BaseImportMissingSymbolCrossLspSuite(V.scalaLTS39)
