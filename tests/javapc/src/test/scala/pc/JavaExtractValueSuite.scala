package pc

import java.net.URI
import java.util.Optional

import scala.meta.internal.jdk.CollectionConverters._
import scala.meta.internal.metals.CompilerOffsetParams
import scala.meta.internal.metals.EmptyCancelToken
import scala.meta.internal.metals.TextEdits
import scala.meta.pc.CodeActionId

import munit.Location
import munit.TestOptions
import org.eclipse.{lsp4j => l}
import tests.pc.BaseJavaPCSuite

class JavaExtractValueSuite extends BaseJavaPCSuite {

  checkEdit(
    "selection",
    """|class A {
       |  int twice(int i) { return i * 2; }
       |  void main() {
       |    System.out.println(<<twice(21)>>);
       |  }
       |}
       |""".stripMargin,
    """|class A {
       |  int twice(int i) { return i * 2; }
       |  void main() {
       |    int twice = twice(21);
       |    System.out.println(twice);
       |  }
       |}
       |""".stripMargin,
  )

  checkEdit(
    "cursor-on-call",
    """|class A {
       |  String getName() { return "a"; }
       |  void main() {
       |    System.out.println(get@@Name().length());
       |  }
       |}
       |""".stripMargin,
    """|class A {
       |  String getName() { return "a"; }
       |  void main() {
       |    String name = getName();
       |    System.out.println(name.length());
       |  }
       |}
       |""".stripMargin,
  )

  checkEdit(
    "imports-type",
    """|import java.util.List;
       |class A {
       |  void main(List<String> xs) {
       |    System.out.println(<<xs.stream().map(String::length).toList()>>);
       |  }
       |}
       |""".stripMargin,
    """|import java.util.List;
       |class A {
       |  void main(List<String> xs) {
       |    List<Integer> list = xs.stream().map(String::length).toList();
       |    System.out.println(list);
       |  }
       |}
       |""".stripMargin,
  )

  checkEdit(
    "adds-import",
    """|class A {
       |  void main() {
       |    System.out.println(<<new java.util.ArrayList<String>()>>);
       |  }
       |}
       |""".stripMargin,
    """|import java.util.ArrayList;
       |
       |class A {
       |  void main() {
       |    ArrayList<String> arrayList = new java.util.ArrayList<String>();
       |    System.out.println(arrayList);
       |  }
       |}
       |""".stripMargin,
  )

  checkEdit(
    "unique-name",
    """|class A {
       |  int size() { return 1; }
       |  void main(int value) {
       |    int size = 2;
       |    System.out.println(<<size() + value>>);
       |  }
       |}
       |""".stripMargin,
    """|class A {
       |  int size() { return 1; }
       |  void main(int value) {
       |    int size = 2;
       |    int value1 = size() + value;
       |    System.out.println(value1);
       |  }
       |}
       |""".stripMargin,
  )

  checkEdit(
    "return-and-if",
    """|class A {
       |  int f(int x) {
       |    if (x > 0) {
       |      return <<x * 2 + 1>>;
       |    }
       |    return 0;
       |  }
       |}
       |""".stripMargin,
    """|class A {
       |  int f(int x) {
       |    if (x > 0) {
       |      int value = x * 2 + 1;
       |      return value;
       |    }
       |    return 0;
       |  }
       |}
       |""".stripMargin,
  )

  checkEdit(
    "left-of-and",
    """|class A {
       |  boolean ok() { return true; }
       |  void main(boolean b) {
       |    if (<<ok()>> && b) {}
       |  }
       |}
       |""".stripMargin,
    """|class A {
       |  boolean ok() { return true; }
       |  void main(boolean b) {
       |    boolean ok = ok();
       |    if (ok && b) {}
       |  }
       |}
       |""".stripMargin,
  )

  checkEdit(
    "lambda-block",
    """|class A {
       |  void main(java.util.List<String> xs) {
       |    xs.forEach(x -> {
       |      System.out.println(<<x.trim()>>);
       |    });
       |  }
       |}
       |""".stripMargin,
    """|class A {
       |  void main(java.util.List<String> xs) {
       |    xs.forEach(x -> {
       |      String trim = x.trim();
       |      System.out.println(trim);
       |    });
       |  }
       |}
       |""".stripMargin,
  )

  checkNone(
    "switch-rule",
    """|class A {
       |  int f() { return 1; }
       |  void main(int k) {
       |    switch (k) {
       |      case 1 -> System.out.println(<<f()>>);
       |      default -> {}
       |    }
       |  }
       |}
       |""".stripMargin,
  )

  checkNone(
    "if-without-braces",
    """|class A {
       |  int f() { return 1; }
       |  void main(boolean b) {
       |    if (b) System.out.println(<<f()>>);
       |  }
       |}
       |""".stripMargin,
  )

  checkNone(
    "right-of-and",
    """|class A {
       |  boolean ok() { return true; }
       |  void main(boolean b) {
       |    if (b && <<ok()>>) {}
       |  }
       |}
       |""".stripMargin,
  )

  checkNone(
    "conditional-branch",
    """|class A {
       |  int f() { return 1; }
       |  int main(boolean b) {
       |    return b ? <<f()>> : 0;
       |  }
       |}
       |""".stripMargin,
  )

  checkEdit(
    "ternary-condition",
    """|class A {
       |  boolean flag() { return true; }
       |  void main() {
       |    int x = <<flag()>> ? 1 : 2;
       |  }
       |}
       |""".stripMargin,
    """|class A {
       |  boolean flag() { return true; }
       |  void main() {
       |    boolean flag = flag();
       |    int x = flag ? 1 : 2;
       |  }
       |}
       |""".stripMargin,
  )

  checkNone(
    "loop-condition",
    """|class A {
       |  boolean more() { return false; }
       |  void main() {
       |    while (<<more()>>) {}
       |  }
       |}
       |""".stripMargin,
  )

  checkNone(
    "lambda-body",
    """|class A {
       |  void main(java.util.List<String> xs) {
       |    xs.forEach(x -> System.out.println(<<x.length()>>));
       |  }
       |}
       |""".stripMargin,
  )

  checkNone(
    "multi-declarator",
    """|class A {
       |  int f() { return 1; }
       |  void main() {
       |    int a = 1, b = <<a + f()>>;
       |  }
       |}
       |""".stripMargin,
  )

  checkNone(
    "pattern-binding",
    """|class A {
       |  void main(Object o) {
       |    if (<<o instanceof String s>> && s.isEmpty()) {}
       |  }
       |}
       |""".stripMargin,
  )

  checkNone(
    "field-initializer",
    """|class A {
       |  int x = <<Integer.parseInt("1")>>;
       |}
       |""".stripMargin,
  )

  checkNone(
    "void-call",
    """|class A {
       |  void main() {
       |    <<System.out.println(1)>>;
       |  }
       |}
       |""".stripMargin,
  )

  checkNone(
    "assignment-target",
    """|class A {
       |  int[] xs = new int[1];
       |  void main() {
       |    <<xs>>[0] = 1;
       |  }
       |}
       |""".stripMargin,
  )

  checkNone(
    "partial-selection",
    """|class A {
       |  void main(int a, int b) {
       |    System.out.println(a <<+ b>>);
       |  }
       |}
       |""".stripMargin,
  )

  checkNone(
    "evaluated-after-side-effect",
    """|class A {
       |  int n = 0;
       |  int next() { return ++n; }
       |  void main() {
       |    System.out.println(next() - <<next()>>);
       |  }
       |}
       |""".stripMargin,
  )

  checkNone(
    "evaluated-after-field-read",
    """|class A {
       |  int n = 0;
       |  int next() { return ++n; }
       |  void main() {
       |    System.out.println(n - <<next()>>);
       |  }
       |}
       |""".stripMargin,
  )

  checkNone(
    "narrowed-constant",
    """|class A {
       |  void main() {
       |    byte b = <<1>>;
       |  }
       |}
       |""".stripMargin,
  )

  checkNone(
    "super-qualifier",
    """|class A {
       |  int f() {
       |    return <<super>>.hashCode();
       |  }
       |}
       |""".stripMargin,
  )

  checkNone(
    "before-qualified-super-call",
    """|class Outer {
       |  class Inner {
       |    Inner(int i) {}
       |  }
       |}
       |class A extends Outer.Inner {
       |  static int f() { return 1; }
       |  A(Outer o) {
       |    o.super(<<f()>>);
       |  }
       |}
       |""".stripMargin,
  )

  checkNone(
    "anonymous-type-argument",
    """|class A {
       |  void main() {
       |    System.out.println(<<java.util.List.of(new Object() {})>>);
       |  }
       |}
       |""".stripMargin,
  )

  checkEdit(
    "shadowed-by-local-class",
    """|class A {
       |  void main() {
       |    class String {}
       |    System.out.println(<<java.lang.String.valueOf(1)>>);
       |  }
       |}
       |""".stripMargin,
    """|class A {
       |  void main() {
       |    class String {}
       |    java.lang.String valueOf = java.lang.String.valueOf(1);
       |    System.out.println(valueOf);
       |  }
       |}
       |""".stripMargin,
  )

  def checkEdit(
      name: TestOptions,
      original: String,
      expected: String,
  )(implicit location: Location): Unit =
    test(name) {
      val (edits, code) = extractEdits(original)
      assert(edits.nonEmpty, "expected an extraction")
      assertNoDiff(TextEdits.applyEdits(code, edits), expected)
    }

  def checkNone(name: TestOptions, original: String)(implicit
      location: Location
  ): Unit =
    test(name) {
      val (edits, _) = extractEdits(original)
      assertEquals(edits, Nil)
    }

  private def extractEdits(original: String): (List[l.TextEdit], String) = {
    val code = original.replace("@@", "").replace("<<", "").replace(">>", "")
    val (cursor, selection) =
      if (original.contains("@@")) (original.indexOf("@@"), None)
      else {
        val start = original.indexOf("<<")
        val end = original.indexOf(">>") - 2
        (start, Some(new l.Range(position(code, start), position(code, end))))
      }
    val params = CompilerOffsetParams(
      URI.create("file:///A.java"),
      code,
      cursor,
      EmptyCancelToken,
    )
    val edits = presentationCompiler
      .codeAction(
        params,
        CodeActionId.ExtractValue,
        Optional.ofNullable[Object](selection.orNull),
      )
      .get()
    (edits.asScala.toList, code)
  }

  private def position(text: String, offset: Int): l.Position = {
    val before = text.substring(0, offset)
    new l.Position(
      before.count(_ == '\n'),
      offset - before.lastIndexOf('\n') - 1,
    )
  }
}
