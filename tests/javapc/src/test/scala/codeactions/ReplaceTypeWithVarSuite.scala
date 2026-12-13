package codeactions

import java.nio.file.Paths

import scala.jdk.CollectionConverters._

import scala.meta.internal.metals.CompilerOffsetParams
import scala.meta.internal.metals.EmptyCancelToken
import scala.meta.internal.metals.TextEdits
import scala.meta.pc.CodeActionId

import munit.Location
import munit.TestOptions
import tests.pc.BaseJavaPCSuite

class ReplaceTypeWithVarSuite extends BaseJavaPCSuite {

  def check(name: TestOptions, original: String, expected: String)(implicit
      loc: Location
  ): Unit =
    test(name) {
      val (code, offset) = params(original)
      val edits = presentationCompiler
        .codeAction(
          CompilerOffsetParams(
            Paths.get("A.java").toUri,
            code,
            offset,
            EmptyCancelToken,
          ),
          CodeActionId.ReplaceTypeWithVar,
          java.util.Optional.empty[Object](),
        )
        .get()
      assertNoDiff(TextEdits.applyEdits(code, edits.asScala.toList), expected)
    }

  def checkNone(name: TestOptions, original: String)(implicit
      loc: Location
  ): Unit =
    check(name, original, original.replace("@@", ""))

  def method(body: String): String =
    s"""|import java.util.*;
        |
        |class A {
        |    static <T> List<T> empty() { return new ArrayList<>(); }
        |    static String text() { return "a"; }
        |    void run() {
        |        $body
        |    }
        |}
        |""".stripMargin

  check(
    "literal",
    method("""String na@@me = "a";"""),
    method("""var name = "a";"""),
  )

  check(
    "final-new-class",
    method("""final ArrayList<String> li@@st = new ArrayList<String>();"""),
    method("""final var list = new ArrayList<String>();"""),
  )

  check(
    "non-generic-method",
    method("""String t@@ = text();"""),
    method("""var t = text();"""),
  )

  check(
    "explicit-type-arguments",
    method("""List<String> l@@ = A.<String>empty();"""),
    method("""var l = A.<String>empty();"""),
  )

  check(
    "cursor-on-type",
    method("""Str@@ing name = "a" + 1;"""),
    method("""var name = "a" + 1;"""),
  )

  checkNone("already-var", method("""var na@@me = "a";"""))

  checkNone("widening", method("""long l@@ = 1;"""))

  checkNone("supertype", method("""Object o@@ = "a";"""))

  checkNone("diamond", method("""ArrayList<String> l@@ = new ArrayList<>();"""))

  checkNone("generic-method", method("""List<String> l@@ = empty();"""))

  checkNone("null", method("""String s@@ = null;"""))

  checkNone("lambda", method("""Runnable r@@ = () -> {};"""))

  checkNone("array-initializer", method("""int[] x@@s = {1, 2};"""))

  checkNone("compound", method("""int a@@ = 1, b = 2;"""))

  checkNone("no-initializer", method("""String na@@me;"""))

  checkNone(
    "field",
    """|class A {
       |    String na@@me = "a";
       |}
       |""".stripMargin,
  )

  checkNone(
    "compound-in-case",
    method(
      """switch (1) { case 0: int a@@ = 1, b = 2; break; default: break; }"""
    ),
  )

  checkNone(
    "type-use-annotation",
    """|class A {
       |    @java.lang.annotation.Target(java.lang.annotation.ElementType.TYPE_USE)
       |    @interface T {}
       |
       |    void run() {
       |        @T String x@@ = "a";
       |    }
       |}
       |""".stripMargin,
  )
}
