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

class ReplaceVarSuite extends BaseJavaPCSuite {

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
          CodeActionId.InsertInferredType,
          java.util.Optional.empty[Object](),
        )
        .get()
      assertNoDiff(TextEdits.applyEdits(code, edits.asScala.toList), expected)
    }

  check(
    "string",
    """|class A {
       |    void run() {
       |        var na@@me = "a" + 1;
       |    }
       |}
       |""".stripMargin,
    """|class A {
       |    void run() {
       |        String name = "a" + 1;
       |    }
       |}
       |""".stripMargin,
  )

  check(
    "generic-with-import",
    """|class A {
       |    void run() {
       |        final v@@ar list = java.util.List.of("a");
       |    }
       |}
       |""".stripMargin,
    """|import java.util.List;
       |
       |class A {
       |    void run() {
       |        final List<String> list = java.util.List.of("a");
       |    }
       |}
       |""".stripMargin,
  )

  check(
    "for-each",
    """|class A {
       |    void run(int[] xs) {
       |        for (var x@@ : xs) {}
       |    }
       |}
       |""".stripMargin,
    """|class A {
       |    void run(int[] xs) {
       |        for (int x : xs) {}
       |    }
       |}
       |""".stripMargin,
  )

  check(
    "explicit-type",
    """|class A {
       |    void run() {
       |        String na@@me = "a";
       |    }
       |}
       |""".stripMargin,
    """|class A {
       |    void run() {
       |        String name = "a";
       |    }
       |}
       |""".stripMargin,
  )

  check(
    "anonymous-class",
    """|class A {
       |    void run() {
       |        var o@@ = new Object() { int x = 1; };
       |    }
       |}
       |""".stripMargin,
    """|class A {
       |    void run() {
       |        var o = new Object() { int x = 1; };
       |    }
       |}
       |""".stripMargin,
  )

  check(
    "lambda-parameter",
    """|class A {
       |    void run() {
       |        var result = java.util.stream.Stream.of("a").map((var x@@) -> x).toList();
       |    }
       |}
       |""".stripMargin,
    """|class A {
       |    void run() {
       |        var result = java.util.stream.Stream.of("a").map((var x) -> x).toList();
       |    }
       |}
       |""".stripMargin,
  )

  check(
    "anonymous-type-argument",
    """|class A {
       |    void run() {
       |        var xs@@ = java.util.List.of(new Object() {});
       |    }
       |}
       |""".stripMargin,
    """|class A {
       |    void run() {
       |        var xs = java.util.List.of(new Object() {});
       |    }
       |}
       |""".stripMargin,
  )

  check(
    "shadowed-by-type-parameter",
    """|class A<String> {
       |    void run() {
       |        var x@@ = "a";
       |    }
       |}
       |""".stripMargin,
    """|class A<String> {
       |    void run() {
       |        java.lang.String x = "a";
       |    }
       |}
       |""".stripMargin,
  )

  check(
    "shadowed-by-member-type",
    """|class A {
       |    static class String {}
       |    void run() {
       |        var x@@ = "a";
       |    }
       |}
       |""".stripMargin,
    """|class A {
       |    static class String {}
       |    void run() {
       |        java.lang.String x = "a";
       |    }
       |}
       |""".stripMargin,
  )

  check(
    "shadowed-by-top-level-type",
    """|class String {}
       |class A {
       |    void run() {
       |        var x@@ = "a";
       |    }
       |}
       |""".stripMargin,
    """|class String {}
       |class A {
       |    void run() {
       |        java.lang.String x = "a";
       |    }
       |}
       |""".stripMargin,
  )
}
