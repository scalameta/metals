package pc

import java.net.URI
import java.util.Optional

import scala.jdk.CollectionConverters._

import scala.meta.internal.metals.CompilerVirtualFileParams

import tests.pc.BaseJavaSemanticdbSuite

class BatchSemanticdbSuite extends BaseJavaSemanticdbSuite {

  test("method-reference-batches-keep-separate-tasks") {
    val input = CompilerVirtualFileParams(
      URI.create("file:///Calls.java"),
      """|class Calls {
         |  String text = "";
         |  Calls() { text.isEmpty(); }
         |  String first() { return text.trim(); }
         |  Runnable second() { return text::trim; }
         |  int other() { return text.length(); }
         |  Runnable nested() { return () -> text.trim(); }
         |}
         |""".stripMargin,
    )
    def symbols(params: CompilerVirtualFileParams) =
      batchTextDocuments(List(params)).head.getOccurrencesList.asScala
        .filter(_.getSymbol.startsWith("java/lang/String#"))
        .map(_.getSymbol)
        .toList

    val full = symbols(input)
    val trim = "java/lang/String#trim()."
    val length = "java/lang/String#length()."
    assert(full.contains(trim))
    assert(full.contains(length))
    assertEquals(
      symbols(input.copy(javaReferenceMethod = Optional.of("trim"))),
      full.filterNot(_ == length),
    )
    assertEquals(
      symbols(input.copy(javaReferenceMethod = Optional.of("length"))),
      full.filterNot(_ == trim),
    )
    assertEquals(symbols(input), full)
  }

  checkBatch(
    "basic",
    Map(
      "A.java" -> """package a;
                    |public class A {
                    |    public String foo() {
                    |        return b.B.greeting();
                    |    }
                    |}
      """.stripMargin,
      "B.java" -> """
                    |package b;
                    |public class B {
                    |    public static String greeting() {
                    |        return "Hello, world!";
                    |    }
                    |}
      """.stripMargin,
    ),
    """|==========
       |file:///A.java
       |   package a;
       |//         ^ reference a/
       |   public class A {
       |//              ^ definition a/A#
       |//              ^ definition a/A#`<init>`().
       |       public String foo() {
       |//            ^^^^^^ reference java/lang/String#
       |//                   ^^^ definition a/A#foo().
       |           return b.B.greeting();
       |//                ^ reference b/
       |//                  ^ reference b/B#
       |//                    ^^^^^^^^ reference b/B#greeting().
       |       }
       |   }
       |      
       |==========
       |file:///B.java
       |
       |   package b;
       |//         ^ reference b/
       |   public class B {
       |//              ^ definition b/B#
       |//              ^ definition b/B#`<init>`().
       |       public static String greeting() {
       |//                   ^^^^^^ reference java/lang/String#
       |//                          ^^^^^^^^ definition b/B#greeting().
       |           return "Hello, world!";
       |       }
       |   }
       |""".stripMargin,
  )
}
