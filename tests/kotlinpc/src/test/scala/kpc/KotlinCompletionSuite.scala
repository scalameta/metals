package kpc

import scala.jdk.CollectionConverters._

class KotlinCompletionSuite extends BaseKotlinPCSuite {

  test("completion-members") {
    val text = main.replace("  val sb", "  u.isA@@\n  val sb")
    assertEquals(completions(text), List("isAdult"))
  }

  test("completion-stdlib-extension") {
    val text = main.replace("  val sb", "  msg.substringB@@\n  val sb")
    assertEquals(
      completions(text),
      List("substringBefore", "substringBeforeLast"),
    )
  }

  test("completion-stdlib-extension-property") {
    val text = main.replace("  val sb", "  msg.lastInd@@\n  val sb")
    assertEquals(
      completions(text),
      List("lastIndex", "lastIndexOf", "lastIndexOfAny"),
    )
  }

  test("completion-stdlib-function") {
    val text = main.replace("  val sb", "  listO@@\n  val sb")
    assertEquals(completions(text), List("listOf", "listOfNotNull"))
  }

  test("completion-stdlib-class") {
    val text = main.replace("  val sb", "  Rege@@\n  val sb")
    assertEquals(completions(text), List("Regex", "RegexOption"))
  }

  test("completion-inside-name") {
    val text = main.replace("msg.uppercase()", "msg.upper@@case()")
    assertEquals(completions(text), List("uppercase"))
  }

  test("completion-class-qualifier") {
    val classes =
      "class Outer { class Nested\n companion object { fun make() = 1 } }\n" +
        "enum class Color { RED }\n"
    def complete(expr: String) =
      completions(main.replace("  val sb", s"  $expr\n  val sb") + classes)
    assertEquals(complete("Outer.Nes@@"), List("Nested"))
    assertEquals(complete("Outer.ma@@"), List("make"))
    assertEquals(complete("Color.RE@@"), List("RED"))
    assertEquals(complete("Integer.MAX_V@@"), List("MAX_VALUE"))
    assertEquals(complete("java.util.Map.Ent@@"), List("Entry"))
    val inImport =
      main.replace(
        "package demo\n",
        "package demo\nimport java.util.Map.Ent@@\n",
      )
    assertEquals(completions(inImport), List("Entry"))
  }

  test("completion-type-qualifier") {
    val classes = "class Outer { class Nested }\n"
    def complete(declaration: String) =
      completions(
        main.replace("  val sb", s"  $declaration\n  val sb") + classes
      )
    assertEquals(
      complete("val x: java.util.concurrent.CountDownL@@? = null"),
      List("CountDownLatch"),
    )
    assertEquals(complete("val y: Outer.Nes@@? = null"), List("Nested"))
    assertEquals(
      complete("val z: java.util.Map.Ent@@<String, Int>? = null"),
      List("Entry"),
    )
    assertEquals(
      complete("val p: java.util.concu@@? = null"),
      List("concurrent"),
    )
    assertEquals(complete("val f: kotlin.collections.listO@@? = null"), Nil)
  }

  /** `text` after the edit of the completion item `label` at `@@`. */
  private def applyCompletion(text: String, label: String): String = {
    val params = at(mainPath, text)
    val item =
      pc.complete(params).get().getItems.asScala.find(_.getLabel == label)
    val edit = item.flatMap(i => Option(i.getTextEdit)).map(_.getLeft)
    val source = params.text
    def offset(p: org.eclipse.lsp4j.Position) =
      source.linesWithSeparators.take(p.getLine).map(_.length).sum +
        p.getCharacter
    edit.fold(s"no text edit for $label in ${clue(item)}") { e =>
      source.substring(0, offset(e.getRange.getStart)) + e.getNewText +
        source.substring(offset(e.getRange.getEnd))
    }
  }

  test("completion-replaces-whole-name") {
    val text = main.replace("msg.uppercase()", "msg.upper@@xyz()")
    assert(
      applyCompletion(text, "uppercase").contains("println(msg.uppercase())")
    )
    val escaped = main.replace("  val sb", "  `wh@@xyz`\n  val sb") +
      "fun `when`() {}\n"
    assert(applyCompletion(escaped, "when").contains("  `when`\n  val sb"))
  }

  test("completion-implicit-receiver-extension") {
    val text = main.replace("  val sb", "  msg.run { substringB@@ }\n  val sb")
    assertEquals(
      completions(text),
      List("substringBefore", "substringBeforeLast"),
    )
  }

  test("completion-empty-prefix") {
    val text = main.replace("  val sb", "  u.@@\n  val sb")
    val items = completions(text)
    for (name <- List("name", "age", "isAdult", "copy"))
      assert(items.contains(name), clue(items))
  }

  test("completion-import-jdk-class") {
    val text = importing("java.util.ArrayL@@")
    assertEquals(completions(text), List("ArrayList"))
  }

  test("completion-import-stdlib-class") {
    val text = importing("kotlin.text.Rege@@")
    assertEquals(completions(text), List("Regex", "RegexOption"))
  }

  test("completion-import-stdlib-function") {
    val text = importing("kotlin.collections.listO@@")
    assertEquals(completions(text), List("listOf", "listOfNotNull"))
  }

  test("completion-import-subpackage") {
    val text = importing("java.ut@@")
    assertEquals(completions(text), List("util"))
  }

  test("completion-import-source-class") {
    val text = importing("demo.Us@@")
    assertEquals(completions(text), List("User"))
  }

  test("completion-qualified-jdk-class") {
    val text =
      main.replace("  val sb", "  val l = java.util.ArrayL@@\n  val sb")
    assertEquals(completions(text), List("ArrayList"))
  }

  test("completion-escaped-names") {
    val text = main.replace("  val sb", "  wh@@\n  val sb") +
      "fun `when`() {}\nclass `white space`\n"
    val items = pc.complete(at(mainPath, text)).get().getItems.asScala
    assertEquals(
      items.map(i => i.getLabel -> i.getInsertText).toList,
      List("when" -> "`when`", "white space" -> "`white space`"),
    )
  }

  test("completion-inside-backticks") {
    val text = main.replace("  val sb", "  `wh@@`\n  val sb") +
      "fun `when`() {}\n"
    val items = pc.complete(at(mainPath, text)).get().getItems.asScala
    assertEquals(
      items.map(i => i.getLabel -> i.getInsertText).toList,
      List("when" -> "when"),
    )
  }

  test("completion-import-extension") {
    val text = importing("kotlin.text.substringB@@")
    assertEquals(
      completions(text),
      List("substringBefore", "substringBeforeLast"),
    )
  }

  test("completion-qualified-skips-extension") {
    val decls = "fun String.shout() = 1\nfun shoutAll() = 1\n"
    syncWith(main + decls, model)
    val text =
      main.replace("  val sb", "  demo.shou@@\n  val sb") + decls
    try assertEquals(completions(text), List("shoutAll"))
    finally syncWith(main, model)
  }

  test("completion-stdlib-inline-only-extensions") {
    for (name <- List("let", "apply", "also")) {
      val text =
        main.replace("  val sb", s"  msg.${name.init}@@\n  val sb")
      assert(completions(text).contains(name), clue(completions(text)))
    }
  }

  test("completion-stdlib-inline-only-functions") {
    for (name <- List("println", "TODO")) {
      val text = main.replace("  val sb", s"  ${name.init}@@\n  val sb")
      assert(completions(text).contains(name), clue(completions(text)))
    }
  }

  test("completion-stdlib-skips-internal") {
    val text = main.replace("  val sb", "  requir@@\n  val sb")
    assertEquals(completions(text), List("require", "requireNotNull"))
  }

  test("completion-stdlib-skips-internal-class") {
    val items = completions(main.replace("  val sb", "  Array@@\n  val sb"))
    assert(items.contains("ArrayDeque"), clue(items))
    assert(!items.contains("ArrayAsCollection"), clue(items))
  }

  test("completion-import-skips-internal") {
    val items = completions(importing("kotlin.text.re@@"))
    assert(items.contains("replace"), clue(items))
    assert(!items.contains("requireNonNegativeLimit"), clue(items))
    val classes = completions(importing("kotlin.collections.Array@@"))
    assert(classes.contains("ArrayDeque"), clue(classes))
    assert(!classes.contains("ArrayAsCollection"), clue(classes))
  }

  test("completion-scope") {
    val text = main.replace("  val sb", "  gre@@\n  val sb")
    assert(completions(text).contains("greet"), clue(completions(text)))
  }

  test("completion-library-constant") {
    val text = importing("kotlin.math.P@@")
    assert(completions(text).contains("PI"), clue(completions(text)))
  }

  test("completion-local") {
    val text = main.replace("  val sb", "  ms@@\n  val sb")
    assertEquals(completions(text), List("msg"))
  }

  test("completion-hides-private-members") {
    val v1 = model.replace(
      "  fun isAdult()",
      "  private fun isSecret() = true\n  fun isAdult()",
    )
    syncWith(main, v1)
    val text = main.replace("  val sb", "  u.is@@\n  val sb")
    assertEquals(completions(text), List("isAdult"))
    syncWith(main, model)
  }

  test("completion-package-hides-private-declarations") {
    val v1 = model + "private fun shoutSecret() = 1\nfun shoutAll() = 1\n" +
      "internal fun shoutHere() = 1\nprivate class ShoutBox\nclass ShoutList\n" +
      "internal class ShoutLocal\n"
    syncWith(main, v1)
    try {
      val qualified = main.replace("  val sb", "  demo.Shou@@\n  val sb")
      assertEquals(completions(qualified), List("ShoutList", "ShoutLocal"))
      assertEquals(
        completions(importing("demo.shou@@")),
        List("shoutAll", "shoutHere"),
      )
    } finally syncWith(main, model)
  }
}
