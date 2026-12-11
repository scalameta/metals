package tests.parsing

import java.nio.file.Paths

import scala.meta.internal.metals.Buffers
import scala.meta.internal.metals.BuildInfo as V
import scala.meta.internal.metals.EmptyReportContext
import scala.meta.internal.metals.MetalsEnrichments.*
import scala.meta.internal.parsing.DocumentLinksProvider
import scala.meta.internal.parsing.Trees
import scala.meta.io.AbsolutePath

import com.google.gson.JsonObject
import org.eclipse.lsp4j
import org.eclipse.lsp4j.DocumentLink
import tests.BaseSuite
import tests.TreeUtils

class DocumentLinksProviderSuite extends BaseSuite {
  import DocumentLinksProviderSuite.*
  val workspace: AbsolutePath = AbsolutePath(Paths.get("."))

  test("url-find-all-links-and-report-correct-ranges") {
    val buffers = new Buffers()
    val path = workspace.resolve("Baz.scala")
    val content =
      """|package foo.bar
         |
         |import baz.quux
         |import zzyx.xxx //Here's a link in comment: https://example.com some more text here
         |
         |http://example.com?wat=This%20is%20a%20compilation%20error%20but%20who%20cares
         |
         |/** Here's a link in Javadoc
         |  * @see https://scala-lang.org
         |  */
         |class Baz {}
         |""".stripMargin
    buffers.put(path, content)
    val provider = newProvider(buffers)
    val obtained = provider.getLinks(path)
    val expected = List(
      documentLink(3, 44, 63, "https://example.com", "https://example.com"),
      documentLink(
        5, 0, 78,
        "http://example.com?wat=This%20is%20a%20compilation%20error%20but%20who%20cares",
        "http://example.com?wat=This is a compilation error but who cares",
      ),
      documentLink(8, 9, 31, "https://scala-lang.org", "https://scala-lang.org"),
    )
    assertEquals(obtained.asScala.toList, expected)
  }

  test("url-malformed-percent-encoding-does-not-crash") {
    val buffers = new Buffers()
    val path = workspace.resolve("Foo.scala")
    val url = "http://example.com/api/%2Z"
    buffers.put(path, url)
    val provider = newProvider(buffers)
    val links = provider.getLinks(path).asScala.toList

    assertEquals(links.length, 1)
    assertEquals(links.head.getTarget, url)
    assertEquals(links.head.getTooltip, url)
  }

  test("url-trailing-dot-stripped") {
    val buffers = new Buffers()
    val path = workspace.resolve("Foo.scala")
    buffers.put(path, "// See https://metals.scalameta.org.")
    val provider = newProvider(buffers)
    val links = provider.getLinks(path).asScala.toList

    assertEquals(links.length, 1)
    assertEquals(links.head.getTarget, "https://metals.scalameta.org")
    assertEquals(links.head.getRange.getStart.getCharacter, 7)
    assertEquals(links.head.getRange.getEnd.getCharacter, 35)
  }

  test("url-trailing-paren-stripped-when-unbalanced") {
    val buffers = new Buffers()
    val path = workspace.resolve("Foo.scala")
    buffers.put(path, "(see http://link.com)")
    val provider = newProvider(buffers)
    val links = provider.getLinks(path).asScala.toList

    assertEquals(links.length, 1)
    assertEquals(links.head.getTarget, "http://link.com")
    assertEquals(links.head.getRange.getStart.getCharacter, 5)
    assertEquals(links.head.getRange.getEnd.getCharacter, 20)
  }

  test("url-balanced-parens-not-stripped") {
    val buffers = new Buffers()
    val path = workspace.resolve("Foo.scala")
    val url = "https://en.wikipedia.org/wiki/Foo_(disambiguation)"
    buffers.put(path, s"// See $url")
    val provider = newProvider(buffers)
    val links = provider.getLinks(path).asScala.toList

    assertEquals(links.length, 1)
    assertEquals(links.head.getTarget, url)
  }

  test("java-link-tag-range-and-data") {
    val buffers = new Buffers()
    val path = workspace.resolve("App.java")
    val content =
      """|/**
         | * Uses {@link com.example.Foo} to do stuff.
         | */
         |class App {}
         |""".stripMargin
    buffers.put(path, content)
    val provider = newProvider(buffers)
    val links = provider.getLinks(path).asScala.toList

    assertEquals(links.length, 1)
    val link = links.head
    assertEquals(link.getRange.getStart.getLine, 1)
    assertEquals(link.getRange.getStart.getCharacter, 15)
    assertEquals(link.getRange.getEnd.getCharacter, 30)
    assertEquals(link.getTooltip, "com.example.Foo")
    assertJavadocData(link, "com.example.Foo")
  }

  test("java-link-tag-captures-full-method-ref") {
    val buffers = new Buffers()
    val path = workspace.resolve("App.java")
    val content =
      """|/**
         | * Use {@link java.util.List#size()} for the count.
         | */
         |class App {}
         |""".stripMargin
    buffers.put(path, content)
    val provider = newProvider(buffers)
    val links = provider.getLinks(path).asScala.toList

    assertEquals(links.length, 1)
    assertEquals(links.head.getRange.getStart.getCharacter, 14)
    assertEquals(links.head.getRange.getEnd.getCharacter, 35)
    assertEquals(links.head.getTooltip, "java.util.List#size()")
  }

  test("java-link-tag-local-method-ref") {
    val buffers = new Buffers()
    val path = workspace.resolve("App.java")
    val content =
      """|/**
         | * Uses {@link #myLocalMethod} to do stuff.
         | */
         |class App {}
         |""".stripMargin
    buffers.put(path, content)
    val provider = newProvider(buffers)
    val links = provider.getLinks(path).asScala.toList

    assertEquals(links.length, 1)
    assertEquals(links.head.getRange.getStart.getCharacter, 15)
    assertEquals(links.head.getRange.getEnd.getCharacter, 29)
    assertEquals(links.head.getTooltip, "#myLocalMethod")
  }

  test("java-empty-link-tag-ignored") {
    val buffers = new Buffers()
    val path = workspace.resolve("App.java")
    val content =
      """|/**
         | * Empty {@link }, {@link} and {@linkplain }, but a real {@link Foo}.
         | */
         |class App {}
         |""".stripMargin
    buffers.put(path, content)
    val provider = newProvider(buffers)
    val links = provider.getLinks(path).asScala.toList

    assertEquals(obtained = links.length, expected = 1)
    assertEquals(obtained = links.head.getTooltip, expected = "Foo")
  }

  test("java-empty-see-tag-ignored") {
    val buffers = new Buffers()
    val path = workspace.resolve("App.java")
    val content =
      """|/**
         | * @see
         | * @see java.util.List
         | */
         |class App {}
         |""".stripMargin
    buffers.put(path, content)
    val provider = newProvider(buffers)
    val links = provider.getLinks(path).asScala.toList

    assertEquals(obtained = links.length, expected = 1)
    assertEquals(obtained = links.head.getTooltip, expected = "java.util.List")
  }

  test("java-see-tag-captures-full-method-ref") {
    val buffers = new Buffers()
    val path = workspace.resolve("App.java")
    val content =
      """|/**
         | * @see java.util.List#add
         | */
         |class App {}
         |""".stripMargin
    buffers.put(path, content)
    val provider = newProvider(buffers)
    val links = provider.getLinks(path).asScala.toList

    assertEquals(links.length, 1)
    assertEquals(links.head.getRange.getStart.getCharacter, 8)
    assertEquals(links.head.getRange.getEnd.getCharacter, 26)
    assertEquals(links.head.getTooltip, "java.util.List#add")
    assertJavadocData(link = links.head, "java.util.List#add")
  }

  test("java-see-tag-method-with-params") {
    val buffers = new Buffers()
    val path = workspace.resolve("App.java")
    val content =
      """|/**
         | * @see #getMaterializedView(ConnectorSession, SchemaTableName)
         | */
         |class App {}
         |""".stripMargin
    buffers.put(path, content)
    val provider = newProvider(buffers)
    val links = provider.getLinks(path).asScala.toList

    assertEquals(links.length, 1)
    assertEquals(
      links.head.getTooltip,
      "#getMaterializedView(ConnectorSession, SchemaTableName)",
    )
    assertEquals(links.head.getRange.getStart.getCharacter, 8)
    assertEquals(links.head.getRange.getEnd.getCharacter, 63)
  }

  test("java-link-tag-label-ignored") {
    val buffers = new Buffers()
    val path = workspace.resolve("App.java")
    val content =
      """|/**
         | * See {@link java.util.List#add addMethod} for details.
         | */
         |class App {}
         |""".stripMargin
    buffers.put(path, content)
    val provider = newProvider(buffers)
    val links = provider.getLinks(path).asScala.toList

    assertEquals(links.length, 1)
    assertEquals(links.head.getTooltip, "java.util.List#add")
    assertEquals(links.head.getRange.getStart.getCharacter, 14)
    assertEquals(links.head.getRange.getEnd.getCharacter, 32)
  }

  test("java-see-tag-label-ignored") {
    val buffers = new Buffers()
    val path = workspace.resolve("App.java")
    val content =
      """|/**
         | * @see java.util.List#add addMethod
         | */
         |class App {}
         |""".stripMargin
    buffers.put(path, content)
    val provider = newProvider(buffers)
    val links = provider.getLinks(path).asScala.toList

    assertEquals(links.length, 1)
    assertEquals(links.head.getTooltip, "java.util.List#add")
    assertEquals(links.head.getRange.getEnd.getCharacter, 26)
  }

  test("java-see-url-not-duplicated") {
    val buffers = new Buffers()
    val path = workspace.resolve("App.java")
    val content =
      """|/**
         | * @see https://example.com/docs
         | */
         |class App {}
         |""".stripMargin
    buffers.put(path, content)
    val provider = newProvider(buffers)
    val links = provider.getLinks(path).asScala.toList

    assertEquals(links.length, 1)
    assertEquals(links.head.getTarget, "https://example.com/docs")
  }

  test("java-see-html-anchor-not-duplicated") {
    val buffers = new Buffers()
    val path = workspace.resolve("App.java")
    val content =
      """|/**
         | * @see <a href="https://example.com/docs">Documentation</a>
         | */
         |class App {}
         |""".stripMargin
    buffers.put(path, content)
    val provider = newProvider(buffers)
    val links = provider.getLinks(path).asScala.toList

    assertEquals(links.length, 1)
    assertEquals(links.head.getTarget, "https://example.com/docs")
  }

  test("java-multiple-javadoc-tags") {
    val buffers = new Buffers()
    val path = workspace.resolve("App.java")
    val content =
      """|/**
         | * Uses {@link com.example.Foo} and {@link com.example.Bar}.
         | */
         |class App {}
         |""".stripMargin
    buffers.put(path, content)
    val provider = newProvider(buffers)
    val links = provider.getLinks(path).asScala.toList

    assertEquals(links.length, 2)
    assertEquals(links(0).getTooltip, "com.example.Foo")
    assertEquals(links(1).getTooltip, "com.example.Bar")
  }

  test("scala-wiki-link-range-and-data") {
    val buffers = new Buffers()
    val path = workspace.resolve("App.scala")
    val content =
      """|package a
         |
         |/**
         | * Uses [[a.Helper]] and
         | * [[scala.Double the number]].
         | */
         |class App
         |""".stripMargin
    buffers.put(path, content)
    val provider = newProvider(buffers)
    val links = provider.getLinks(path).asScala.toList

    assertEquals(
      links.map(link => (link.getRange, link.getTooltip, link.getTarget)),
      List(
        (range(3, 10, 18), "a.Helper", null),
        (range(4, 5, 17), "scala.Double", null),
      ),
    )
    links.foreach(link =>
      assertEquals(dataUri(link), Some(path.toURI.toString))
    )
  }

  test("scala-wiki-link-in-any-comment") {
    val buffers = new Buffers()
    val path = workspace.resolve("App.scala")
    val content =
      """|// [[a.LineComment]]
         |/* [[a.BlockComment]] */
         |/** [[a.Scaladoc]] */
         |class App {
         |  val s = "[[a.StringLiteral]]"
         |}
         |""".stripMargin
    buffers.put(path, content)
    val provider = newProvider(buffers)
    val links = provider.getLinks(path).asScala.toList

    assertEquals(
      links.map(_.getTooltip),
      List("a.LineComment", "a.BlockComment", "a.Scaladoc"),
    )
  }

  test("scala-wiki-link-after-fallback-dialect-parse") {
    val buffers = new Buffers()
    val path = workspace.resolve("A.scala")
    val trees =
      new Trees(buffers, TreeUtils.getScalaVersionSelector(Some(V.scala3)))(
        using EmptyReportContext
      )
    val provider = new DocumentLinksProvider(buffers, trees, None)
    buffers.put(
      path,
      """|import language.experimental.captureChecking
         |/** See [[a.Old]] */
         |class A {
         |""".stripMargin,
    )
    trees.didChange(path)
    buffers.put(
      path,
      """|import language.experimental.captureChecking
         |/** See [[a.New]] */
         |class A { def f(x: A^): Unit = () }
         |""".stripMargin,
    )
    trees.didChange(path)
    val links = provider.getLinks(path).asScala.toList

    assertEquals(links.map(_.getTooltip), List("a.New"))
  }

  test("scala-wiki-link-url-left-to-url-link") {
    val buffers = new Buffers()
    val path = workspace.resolve("App.scala")
    val content =
      """|/** See [[https://example.com]] and [[https://x.y/z the docs]]. */
         |class App
         |""".stripMargin
    buffers.put(path, content)
    val provider = newProvider(buffers)
    val links = provider.getLinks(path).asScala.toList

    assertEquals(
      links.map(_.getTarget),
      List("https://example.com", "https://x.y/z"),
    )
  }

  test("scala-wiki-link-across-lines-skipped") {
    val buffers = new Buffers()
    val path = workspace.resolve("App.scala")
    val content =
      """|/** See [[
         | *   scala.Option]] and [[a.B]] */
         |class App
         |""".stripMargin
    buffers.put(path, content)
    val provider = newProvider(buffers)
    val links = provider.getLinks(path).asScala.toList

    assertEquals(links.map(_.getTooltip), List("a.B"))
  }

  test("scala-wiki-link-with-uri-scheme-skipped") {
    val buffers = new Buffers()
    val path = workspace.resolve("App.scala")
    val content =
      """|/** [[ftp://x.org/f]] [[mailto:a@b.c]] [[HTTP://X.ORG]] [[file:///tmp/x]]
         | * [[http.Client]] [[List.::]] [[foo(x:Int)*]] */
         |class App
         |""".stripMargin
    buffers.put(path, content)
    val provider = newProvider(buffers)
    val links = provider.getLinks(path).asScala.toList

    assertEquals(
      links.map(_.getTooltip),
      List("http.Client", "List.::", "foo(x:Int)*"),
    )
  }

  test("scala-wiki-link-with-title-across-lines") {
    val buffers = new Buffers()
    val path = workspace.resolve("App.scala")
    val content =
      """|/** See [[a.B the
         | * title]] and [[a.C]]. */
         |class App
         |""".stripMargin
    buffers.put(path, content)
    val provider = newProvider(buffers)
    val links = provider.getLinks(path).asScala.toList

    assertEquals(links.map(_.getTooltip), List("a.B", "a.C"))
  }

  test("scala-wiki-link-in-code-block") {
    val buffers = new Buffers()
    val path = workspace.resolve("App.scala")
    val content =
      """|/** Uses [[a.B]].
         | * {{{
         | *   val d = [[a.D]]
         | * }}}
         | * And [[a.C]].
         | */
         |class App
         |""".stripMargin
    buffers.put(path, content)
    val provider = newProvider(buffers)
    val links = provider.getLinks(path).asScala.toList

    assertEquals(links.map(_.getTooltip), List("a.B", "a.D", "a.C"))
  }

  test("resolve-link-with-non-file-uri") {
    val provider = newProvider(new Buffers())
    val data = new JsonObject()
    data.addProperty("uri", "untitled:Untitled-1")
    val link = new DocumentLink(range(0, 0, 3))
    link.setData(data)

    assertEquals(provider.resolve(link).getTarget, null)
  }

  test("resolve-url-link-unchanged") {
    val buffers = new Buffers()
    val provider = newProvider(buffers)

    val link = documentLink(0, 0, 20, "https://example.com", "Example")
    val resolved = provider.resolve(link)

    assertEquals(resolved.getTarget, "https://example.com")
  }

  test("resolve-javadoc-link-without-definition-provider") {
    val buffers = new Buffers()
    val provider = newProvider(buffers)

    val data = new JsonObject()
    data.addProperty("symbol", "java.util.List#add")
    data.addProperty("uri", "file:///test/App.java")

    val link = new DocumentLink()
    link.setData(data)
    link.setTooltip("java.util.List#add")
    link.setRange(
      new lsp4j.Range(
        new lsp4j.Position(0, 0),
        new lsp4j.Position(0, 10),
      )
    )

    val resolved = provider.resolve(link)
    assert(
      resolved.getTarget == null,
      "target should remain null without definition provider",
    )
  }
}

object DocumentLinksProviderSuite {

  def newProvider(buffers: Buffers): DocumentLinksProvider = {
    val trees = new Trees(buffers, TreeUtils.getScalaVersionSelector(None))(
      using EmptyReportContext
    )
    new DocumentLinksProvider(buffers, trees, None)
  }

  def documentLink(
      line: Int,
      start: Int,
      end: Int,
      target: String,
      tooltip: String,
  ): DocumentLink = {
    val result = new DocumentLink()
    result.setRange(
      new lsp4j.Range(
        new lsp4j.Position(line, start),
        new lsp4j.Position(line, end),
      )
    )
    result.setTarget(target)
    result.setTooltip(tooltip)
    result
  }

  def range(line: Int, start: Int, end: Int): lsp4j.Range =
    new lsp4j.Range(
      new lsp4j.Position(line, start),
      new lsp4j.Position(line, end),
    )

  def dataUri(link: DocumentLink): Option[String] =
    Option(link.getData).collect { case obj: JsonObject =>
      obj.get("uri").getAsString
    }

  def assertJavadocData(link: DocumentLink, expectedSymbol: String): Unit = {
    assert(link.getData != null, "data must not be null")
    val obj = link.getData.asInstanceOf[JsonObject]
    assert(
      obj.get("symbol").getAsString == expectedSymbol,
      s"expected symbol '$expectedSymbol' but got '${obj.get("symbol").getAsString}'",
    )
    assert(obj.get("uri").getAsString.nonEmpty, "uri in data must not be empty")
  }
}
