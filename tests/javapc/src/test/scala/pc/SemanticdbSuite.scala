package pc

import java.net.URI
import java.nio.charset.StandardCharsets

import scala.meta.internal.io.FileIO
import scala.meta.internal.jdk.CollectionConverters._
import scala.meta.internal.metals.CompilerVirtualFileParams
import scala.meta.internal.metals.JdkSources
import scala.meta.internal.{semanticdb => s}

import tests.pc.BaseJavaSemanticdbSuite

class SemanticdbSuite extends BaseJavaSemanticdbSuite {

  check(
    "basic",
    """
      |class A {
      |    public int foo() {
      |        int x = 1;
      |        x = x + 1;
      |        return x;
      |    }
      |}
      """.stripMargin,
    """|   package basic;
       |//         ^^^^^ reference basic/
       |
       |   class A {
       |//       ^ definition basic/A#
       |//       ^ definition basic/A#`<init>`().
       |       public int foo() {
       |//                ^^^ definition basic/A#foo().
       |           int x = 1;
       |//             ^ definition local0
       |           x = x + 1;
       |//         ^ reference local0
       |//             ^ reference local0
       |           return x;
       |//                ^ reference local0
       |       }
       |   }
       |""".stripMargin,
  )

  check(
    "record",
    """
      |package example;
      |record Point(int x, int y) {
      |    public int sum() {
      |        return x + y;
      |    }
      |}
      """.stripMargin,
    """|package record;
       |//         ^^^^^^ reference record/
       |
       |   package example;
       |// ^ diagnostic - error class, interface, enum, or record expected
       |   record Point(int x, int y) {
       |//        ^^^^^ definition record/Point#
       |//        ^^^^^ definition record/Point#`<init>`().
       |//                  ^ definition local0
       |//                  ^ definition record/Point#x().
       |//                         ^ definition local1
       |//                         ^ definition record/Point#y().
       |       public int sum() {
       |//                ^^^ definition record/Point#sum().
       |           return x + y;
       |//                ^ reference record/Point#x().
       |//                    ^ reference record/Point#y().
       |       }
       |   }
       |""".stripMargin,
  )

  test("jdk") {
    val jdkSources = JdkSources().fold(error => fail(error.toString), identity)
    var isFound = false
    FileIO.withJarFileSystem(jdkSources, create = false, close = true) { root =>
      FileIO.listAllFilesRecursively(root).foreach { file =>
        if (file.toNIO.toString.endsWith("/java/lang/String.java")) {
          isFound = true
          val text = FileIO.slurp(file, StandardCharsets.UTF_8)
          val doc = textDocument(text, file.toNIO.toUri)
          assert(clue(doc).getOccurrencesCount() > 1_000)
        }
      }
    }
    assert(isFound, "java/lang/String.java not found")
  }

  test("overridden-symbols-order") {
    val code =
      """|package overrides;
         |
         |interface Contract { void run(); }
         |interface OtherContract { void run(); }
         |interface HasHash { int hashCode(); }
         |class Parent implements Contract {
         |  @Override public void run() {}
         |}
         |class Child extends Parent implements OtherContract, HasHash {
         |  @Override public void run() {}
         |  @Override public int hashCode() { return 1; }
         |}
         |class Hashed implements HasHash {
         |  @Override public int hashCode() { return 1; }
         |}
         |""".stripMargin
    val doc = textDocument(code, URI.create("file:///Overrides.java"))
    def overridden(symbol: String): List[String] =
      doc.getSymbolsList.asScala
        .find(_.getSymbol == symbol)
        .map(_.getOverriddenSymbolsList.asScala.toList)
        .getOrElse(fail(s"missing symbol $symbol"))

    assertEquals(
      overridden("overrides/Child#run()."),
      List(
        "overrides/Parent#run().",
        "overrides/OtherContract#run().",
        "overrides/Contract#run().",
      ),
    )
    assertEquals(
      overridden("overrides/Child#hashCode()."),
      List(
        "overrides/HasHash#hashCode().",
        "java/lang/Object#hashCode().",
      ),
    )
    // Object and HasHash are both direct supertypes, superclass goes first
    assertEquals(
      overridden("overrides/Hashed#hashCode()."),
      List(
        "java/lang/Object#hashCode().",
        "overrides/HasHash#hashCode().",
      ),
    )
  }

  test("scalameta-proto-compatibility") {
    val code =
      """|package protocompat;
         |
         |import java.lang.annotation.Retention;
         |import java.lang.annotation.RetentionPolicy;
         |
         |@Retention(value = RetentionPolicy.RUNTIME)
         |@interface MyAnnotation {
         |    String name() default "";
         |    int count() default 0;
         |}
         |
         |@MyAnnotation(name = "test", count = 42)
         |class AnnotatedClass {
         |    @MyAnnotation(name = "method")
         |    public void annotatedMethod() {}
         |}
         |""".stripMargin
    val uri = URI.create("file:///ProtoCompat.java")
    val pcParams = CompilerVirtualFileParams(uri, code)
    val bytes = presentationCompiler.semanticdbTextDocument(pcParams).get()

    val scalametaDoc = s.TextDocument.parseFrom(bytes)
    assert(
      scalametaDoc.uri.nonEmpty,
      "scalameta should parse jsemanticdb output",
    )

    val allAnnotations = scalametaDoc.symbols.flatMap(_.annotations)
    assertNoDiff(
      allAnnotations.mkString("\n"),
      """|AnnotationTree(TypeRef(Empty,java/lang/annotation/Retention#,Vector()),Vector(AssignTree(IdTree(java/lang/annotation/Retention#value().),SelectTree(IdTree(java/lang/annotation/RetentionPolicy#),Some(IdTree(java/lang/annotation/RetentionPolicy#RUNTIME.))))))
         |AnnotationTree(TypeRef(Empty,protocompat/MyAnnotation#,Vector()),Vector(AssignTree(IdTree(protocompat/MyAnnotation#name().),LiteralTree(StringConstant(test))), AssignTree(IdTree(protocompat/MyAnnotation#count().),LiteralTree(IntConstant(42)))))
         |AnnotationTree(TypeRef(Empty,protocompat/MyAnnotation#,Vector()),Vector(AssignTree(IdTree(protocompat/MyAnnotation#name().),LiteralTree(StringConstant(method)))))
         |""".stripMargin,
    )

    val assignTrees = allAnnotations.flatMap(_.arguments).collect {
      case s.AssignTree(lhs, rhs) => (lhs, rhs)
    }

    assertNoDiff(
      assignTrees.mkString("\n"),
      """|(IdTree(java/lang/annotation/Retention#value().),SelectTree(IdTree(java/lang/annotation/RetentionPolicy#),Some(IdTree(java/lang/annotation/RetentionPolicy#RUNTIME.))))
         |(IdTree(protocompat/MyAnnotation#name().),LiteralTree(StringConstant(test)))
         |(IdTree(protocompat/MyAnnotation#count().),LiteralTree(IntConstant(42)))
         |(IdTree(protocompat/MyAnnotation#name().),LiteralTree(StringConstant(method)))
         |""".stripMargin,
    )

  }

}
