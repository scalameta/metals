package tests.mbt

import java.nio.file.Files
import java.nio.file.Paths

import scala.meta.dialects
import scala.meta.internal.metals.Buffers
import scala.meta.internal.metals.mbt.IndexedDocument
import scala.meta.internal.metals.mbt.ScalaHeaderClass
import scala.meta.internal.metals.mbt.ScalaHeaderClassPath
import scala.meta.internal.mtags.Mtags
import scala.meta.io.AbsolutePath

import com.google.turbine.binder.ClassPathBinder
import com.google.turbine.binder.sym.ClassSymbol

class ScalaHeaderClassPathSuite extends munit.FunSuite {

  private def headerClasses(code: String): Set[ScalaHeaderClass] = {
    val file = AbsolutePath(Files.createTempDirectory("headers"))
      .resolve("Foo.scala")
    val buffers = Buffers()
    buffers.put(file, code)
    ScalaHeaderClass.fromSymbols(
      IndexedDocument
        .fromFile(file, Mtags.testingSingleton, buffers, dialects.Scala3)
        .symbols
    )
  }

  private def check(name: String, code: String, expected: String)(using
      munit.Location
  ): Unit =
    test(name) {
      val obtained = headerClasses(code).toList.sortBy(_.binaryName).map { c =>
        val kind = if (c.isInterface) "interface" else "class"
        s"$kind ${c.binaryName}" + c.outer.fold("")((outer, _) => s" in $outer")
      }
      assertNoDiff(obtained.mkString("\n"), expected)
    }

  check(
    "toplevel",
    """|package a.b
       |class Foo
       |object Foo
       |trait Bar
       |object Module { val x = 1 }
       |""".stripMargin,
    """|interface a/b/Bar
       |class a/b/Foo
       |class a/b/Foo$
       |class a/b/Module
       |class a/b/Module$
       |""".stripMargin,
  )

  check(
    "empty-package",
    "class Foo",
    "class Foo",
  )

  check(
    "nested",
    """|package a
       |class Foo {
       |  class Inner {
       |    trait Deep
       |  }
       |  object InClass
       |}
       |object Module {
       |  class InObject
       |}
       |trait Bar {
       |  class InTrait
       |}
       |""".stripMargin,
    """|interface a/Bar
       |class a/Foo
       |class a/Foo$Inner in a/Foo
       |interface a/Foo$Inner$Deep in a/Foo$Inner
       |class a/Module
       |class a/Module$
       |""".stripMargin,
  )

  check(
    "enum",
    """|package a
       |enum Color { case Red, Green }
       |enum Shape {
       |  case Circle(radius: Int)
       |}
       |class Foo
       |""".stripMargin,
    """|class a/Color
       |class a/Foo
       |class a/Shape
       |""".stripMargin,
  )

  test("classfiles-take-precedence") {
    val library = Paths.get(
      classOf[Option[?]]
        .getProtectionDomain()
        .getCodeSource()
        .getLocation()
        .toURI()
    )
    val classpath = new ScalaHeaderClassPath(
      ClassPathBinder.bindClasspath(java.util.List.of(library)),
      headerClasses("package scala\nclass Option\nclass Missing\n"),
    )
    def methods(name: String) =
      classpath.env().get(new ClassSymbol(name)).methods().size()
    assert(clue(methods("scala/Option")) > 0)
    assertEquals(methods("scala/Missing"), 0)
    assert(classpath.env().get(new ClassSymbol("scala/Unknown")) == null)
  }
}
