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
}
