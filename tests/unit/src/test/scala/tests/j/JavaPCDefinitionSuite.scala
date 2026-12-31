package tests.j

import tests.TestingServer

class JavaPCDefinitionSuite extends BaseJavaPCSuite("java-pc-definition") {

  testLSP("jdk-virtualdoc".tag(TestingServer.virtualDocTag)) {
    cleanWorkspace()
    for {
      _ <- initialize(
        """|
           |/metals.json
           |{
           |  "a": {}
           |}
           |/a/src/main/java/a/Example.java
           |package a;
           |
           |public class Example {
           |  public static String name = "Alice";
           |}
           |""".stripMargin
      )
      _ <- server.didOpen("a/src/main/java/a/Example.java")
      locs <- server.assertDefinition(
        "a/src/main/java/a/Example.java",
        "Str@@ing name",
        """|src.zip!/java.base/java/lang/String.java:LINE:COLUMN: definition
           |public final class String
           |                   ^^^^^^
           |""".stripMargin,
        redactLineNumbers = true,
      )
      loc = locs.head
      _ <- server.didOpen(loc.getUri())
      _ <- server.assertDefinition(
        loc.getUri(),
        "return new String(da@@ta);",
        """|src.zip!/java.base/java/lang/String.java:LINE:COLUMN: definition
           |    public static String valueOf(char data[]) {
           |                                      ^^^^
           |""".stripMargin,
        redactLineNumbers = true,
      )
      _ <- server.assertDefinition(
        loc.getUri(),
        "int l@@ength = asb.length();",
        """|src.zip!/java.base/java/lang/String.java:LINE:COLUMN: definition
           |        int length = asb.length();
           |            ^^^^^^
           |""".stripMargin,
        redactLineNumbers = true,
      )
      _ <- server.assertDefinition(
        loc.getUri(),
        "(AbstractS@@tringBuilder sb)",
        """|src.zip!/java.base/java/lang/AbstractStringBuilder.java:LINE:COLUMN: definition
           |abstract class AbstractStringBuilder implements Appendable, CharSequence {
           |               ^^^^^^^^^^^^^^^^^^^^^
           |""".stripMargin,
        redactLineNumbers = true,
      )
    } yield ()
  }

  testLSP("cross-file-sourcepath") {
    cleanWorkspace()
    val a = "a/src/main/java/a/Example.java"
    for {
      _ <- initialize(
        s"""|
            |/metals.json
            |{
            |  "a": {}
            |}
            |/whatever/Foo.java
            |package whatever;
            |public class Foo {
            |  public static String alice = "Alice";
            |}
            |/$a
            |package a;
            |
            |public class Example {
            |  public static String name = whatever.Foo.alice;
            |}
            |""".stripMargin
      )
      _ <- server.didOpen(a)
      _ = assertNoDiagnostics()
      decodeURI =
        s"metalsDecode:${server.toPath(a).toURI}.semanticdb-detailed"
      _ <- server.executeDecodeFileCommand(decodeURI)
      _ <- server.assertDefinition(
        a,
        "whatever.Foo.ali@@ce",
        """|whatever/Foo.java:3:24: definition
           |  public static String alice = "Alice";
           |                       ^^^^^
           |""".stripMargin,
      )
    } yield ()
  }

  test("scala-outline") {
    cleanWorkspace()
    val main = "a/src/main/java/a/Main.java"
    for {
      _ <- initialize(
        s"""|
            |/metals.json
            |{
            |  "a": {}
            |}
            |/a/src/main/scala/a/Foo.scala
            |package a
            |
            |class Foo {
            |  def bar(x: Int): Int = x
            |}
            |object Foo {
            |  val Prefix: String = ""
            |  def make(): Foo = new Foo
            |}
            |/$main
            |package a;
            |
            |public class Main {
            |  int a = new Foo().bar(1);
            |  String b = Foo$$.MODULE$$.Prefix();
            |  Foo c = Foo.make();
            |}
            |""".stripMargin
      )
      _ <- server.didOpen(main)
      _ <- server.assertDefinition(
        main,
        "new Foo().b@@ar(1)",
        """|a/src/main/scala/a/Foo.scala:4:7: definition
           |  def bar(x: Int): Int = x
           |      ^^^
           |""".stripMargin,
      )
      _ <- server.assertDefinition(
        main,
        ".Pre@@fix()",
        """|a/src/main/scala/a/Foo.scala:7:7: definition
           |  val Prefix: String = ""
           |      ^^^^^^
           |""".stripMargin,
      )
      _ <- server.assertDefinition(
        main,
        "Foo.ma@@ke()",
        """|a/src/main/scala/a/Foo.scala:8:7: definition
           |  def make(): Foo = new Foo
           |      ^^^^
           |""".stripMargin,
      )
      _ <- server.assertDefinition(
        main,
        "F@@oo c =",
        """|a/src/main/scala/a/Foo.scala:3:7: definition
           |class Foo {
           |      ^^^
           |""".stripMargin,
      )
    } yield ()
  }

  // The outline comes from an older text, but the position has to be current.
  test("scala-outline-changed-source") {
    cleanWorkspace()
    val foo = "a/src/main/scala/a/Foo.scala"
    val main = "a/src/main/java/a/Main.java"
    for {
      _ <- initialize(
        s"""|
            |/metals.json
            |{
            |  "a": {}
            |}
            |/$foo
            |package a
            |
            |class Foo {
            |  def first: Int = 1
            |  def bar(x: Int): Int = x
            |}
            |/$main
            |package a;
            |
            |public class Main {
            |  int a = new Foo().bar(1);
            |}
            |""".stripMargin
      )
      _ <- server.didOpen(main)
      _ <- server.assertDefinition(
        main,
        "new Foo().b@@ar(1)",
        """|a/src/main/scala/a/Foo.scala:5:7: definition
           |  def bar(x: Int): Int = x
           |      ^^^
           |""".stripMargin,
      )
      _ <- server.didOpen(foo)
      // The outline is updated only after saving
      _ <- server.didChange(foo)(_.replace("class", "// one\n// two\nclass"))
      _ <- server.assertDefinition(
        main,
        "new Foo().b@@ar(1)",
        """|a/src/main/scala/a/Foo.scala:7:7: definition
           |  def bar(x: Int): Int = x
           |      ^^^
           |""".stripMargin,
      )
      // The last outline without syntax errors is used
      _ <- server.didChange(foo)(
        _.replace("  def first", "  def broken(\n  def first")
      )
      _ <- server.didSave(foo)
      _ <- server.assertDefinition(
        main,
        "new Foo().b@@ar(1)",
        """|a/src/main/scala/a/Foo.scala:8:7: definition
           |  def bar(x: Int): Int = x
           |      ^^^
           |""".stripMargin,
      )
    } yield ()
  }

  // There is no earlier outline, so it comes from the saved file.
  test("scala-outline-unsaved-syntax-error") {
    cleanWorkspace()
    val foo = "a/src/main/scala/a/Foo.scala"
    val main = "a/src/main/java/a/Main.java"
    for {
      _ <- initialize(
        s"""|
            |/metals.json
            |{
            |  "a": {}
            |}
            |/$foo
            |package a
            |
            |class Foo {
            |  def first: Int = 1
            |  def bar(x: Int): Int = x
            |}
            |/$main
            |package a;
            |
            |public class Main {
            |  int a = new Foo().bar(1);
            |}
            |""".stripMargin
      )
      _ <- server.didOpen(foo)
      _ <- server.didChange(foo)(
        _.replace("  def first", "  def broken(\n  def first")
      )
      _ <- server.didOpen(main)
      _ <- server.assertDefinition(
        main,
        "new Foo().b@@ar(1)",
        """|a/src/main/scala/a/Foo.scala:6:7: definition
           |  def bar(x: Int): Int = x
           |      ^^^
           |""".stripMargin,
      )
    } yield ()
  }

  // Members that are only in the outline lead to the class or object they're from.
  test("scala-outline-synthetic") {
    cleanWorkspace()
    val main = "a/src/main/java/a/Main.java"
    for {
      _ <- initialize(
        s"""|
            |/metals.json
            |{
            |  "a": {}
            |}
            |/a/src/main/scala/a/Foo.scala
            |package a
            |
            |case class Plain(x: Int)
            |object WithApply {
            |  def apply(s: String): WithApply = new WithApply(1)
            |}
            |case class WithApply(x: Int)
            |object Outer {
            |  object Inner
            |  case class Inner(x: Int)
            |}
            |class Child extends Runnable { def run(): Unit = () }
            |/$main
            |package a;
            |
            |public class Main {
            |  Object a = Plain.apply(1);
            |  Object b = Plain$$.MODULE$$.apply(2);
            |  Object c = WithApply.apply(3);
            |  Object d = WithApply.apply("");
            |  Object e = WithApply$$.MODULE$$;
            |  Object f = Outer.Inner$$.MODULE$$.apply(4);
            |  String g = new Child().toString();
            |}
            |""".stripMargin
      )
      _ <- server.didOpen(main)
      _ <- server.assertDefinition(
        main,
        "Plain.app@@ly(1)",
        """|a/src/main/scala/a/Foo.scala:3:12: definition
           |case class Plain(x: Int)
           |           ^^^^^
           |""".stripMargin,
      )
      _ <- server.assertDefinition(
        main,
        "app@@ly(2)",
        """|a/src/main/scala/a/Foo.scala:3:12: definition
           |case class Plain(x: Int)
           |           ^^^^^
           |""".stripMargin,
      )
      _ <- server.assertDefinition(
        main,
        "app@@ly(3)",
        """|a/src/main/scala/a/Foo.scala:7:12: definition
           |case class WithApply(x: Int)
           |           ^^^^^^^^^
           |""".stripMargin,
      )
      _ <- server.assertDefinition(
        main,
        "app@@ly(\"\")",
        """|a/src/main/scala/a/Foo.scala:5:7: definition
           |  def apply(s: String): WithApply = new WithApply(1)
           |      ^^^^^
           |""".stripMargin,
      )
      _ <- server.assertDefinition(
        main,
        "WithApply$.MOD@@ULE$",
        """|a/src/main/scala/a/Foo.scala:4:8: definition
           |object WithApply {
           |       ^^^^^^^^^
           |""".stripMargin,
      )
      _ <- server.assertDefinition(
        main,
        "Inner$.MOD@@ULE$",
        """|a/src/main/scala/a/Foo.scala:9:10: definition
           |  object Inner
           |         ^^^^^
           |""".stripMargin,
      )
      _ <- server.assertDefinition(
        main,
        "app@@ly(4)",
        """|a/src/main/scala/a/Foo.scala:10:14: definition
           |  case class Inner(x: Int)
           |             ^^^^^
           |""".stripMargin,
      )
      _ <- server.assertDefinition(
        main,
        "toStr@@ing()",
        """|a/src/main/scala/a/Foo.scala:12:7: definition
           |class Child extends Runnable { def run(): Unit = () }
           |      ^^^^^
           |""".stripMargin,
      )
    } yield ()
  }

  // Private members are not in the outline, so overloads are numbered differently.
  test("scala-outline-private-overloads") {
    cleanWorkspace()
    val main = "a/src/main/java/a/Main.java"
    for {
      _ <- initialize(
        s"""|
            |/metals.json
            |{
            |  "a": {}
            |}
            |/a/src/main/scala/a/Foo.scala
            |package a
            |
            |class Foo(x: Int) {
            |  def this(s: String) = this(1)
            |  private def bar(x: Int): Int = x
            |  def bar(x: String): Int = 1
            |  def bar(x: Boolean): Int = 2
            |}
            |object Foo {
            |  private def make(x: Int): Int = x
            |  def make(x: String): Int = 1
            |}
            |case class Point(x: Int)
            |object Point {
            |  private def apply(x: String): Point = new Point(1)
            |}
            |/$main
            |package a;
            |
            |public class Main {
            |  int a = new Foo(1).bar("");
            |  int b = new Foo("").bar(true);
            |  int c = Foo.make("");
            |  int d = Foo$$.MODULE$$.make("");
            |  Point e = Point.apply(1);
            |}
            |""".stripMargin
      )
      _ <- server.didOpen(main)
      _ <- server.assertDefinition(
        main,
        "b@@ar(\"\")",
        """|a/src/main/scala/a/Foo.scala:6:7: definition
           |  def bar(x: String): Int = 1
           |      ^^^
           |""".stripMargin,
      )
      _ <- server.assertDefinition(
        main,
        "b@@ar(true)",
        """|a/src/main/scala/a/Foo.scala:7:7: definition
           |  def bar(x: Boolean): Int = 2
           |      ^^^
           |""".stripMargin,
      )
      _ <- server.assertDefinition(
        main,
        "Foo.ma@@ke(\"\")",
        """|a/src/main/scala/a/Foo.scala:11:7: definition
           |  def make(x: String): Int = 1
           |      ^^^^
           |""".stripMargin,
      )
      _ <- server.assertDefinition(
        main,
        "MODULE$.ma@@ke(\"\")",
        """|a/src/main/scala/a/Foo.scala:11:7: definition
           |  def make(x: String): Int = 1
           |      ^^^^
           |""".stripMargin,
      )
      _ <- server.assertDefinition(
        main,
        "app@@ly(1)",
        """|a/src/main/scala/a/Foo.scala:13:12: definition
           |case class Point(x: Int)
           |           ^^^^^
           |""".stripMargin,
      )
    } yield ()
  }
}
