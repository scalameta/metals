package tests.mbt

import scala.meta.internal.metals.mbt.ScalaJavaOutlineGenerator

import munit.Location
import tests.BaseSuite

class ScalaJavaOutlineGeneratorSuite extends BaseSuite {

  def check(
      name: String,
      scala: String,
      expected: String,
  )(implicit loc: Location): Unit =
    test(name) {
      val outlines =
        ScalaJavaOutlineGenerator.generate("A.scala", scala).getOrElse(Nil)
      val obtained = outlines
        .map(o => s"// ${o.binaryName} (${o.semanticdbSymbol})\n${o.text}")
        .mkString("\n")
      assertNoDiff(obtained, expected)
    }

  check(
    "class-with-companion",
    """|package example
       |
       |class ScalaFormatter {
       |  def format(s: String): String = ScalaFormatter.Prefix + s + "!"
       |  private def hidden: Int = 1
       |}
       |
       |object ScalaFormatter {
       |  val Prefix: String = ">> "
       |}
       |""".stripMargin,
    """|// example.ScalaFormatter (example/ScalaFormatter#)
       |package example;
       |
       |public class ScalaFormatter {
       |  public ScalaFormatter() {}
       |  public java.lang.String format(java.lang.String s) { throw null; }
       |  public static java.lang.String Prefix() { throw null; }
       |}
       |
       |// example.ScalaFormatter$ (example/ScalaFormatter.)
       |package example;
       |
       |public final class ScalaFormatter$ {
       |  public static final ScalaFormatter$ MODULE$ = null;
       |  public java.lang.String Prefix() { throw null; }
       |}
       |""".stripMargin,
  )

  check(
    "case-class",
    """|package a.b
       |
       |case class Person(name: String, age: Int)(implicit ord: Ordering[Int]) {
       |  def greet = s"Hello $name"
       |  var counter = 0
       |}
       |""".stripMargin,
    """|// a.b.Person (a/b/Person#)
       |package a.b;
       |
       |public class Person implements scala.Product, java.io.Serializable {
       |  public Person(java.lang.String name, int age, scala.math.Ordering<java.lang.Object> ord) {}
       |  public java.lang.String name() { throw null; }
       |  public int age() { throw null; }
       |  public java.lang.String greet() { throw null; }
       |  public int counter() { throw null; }
       |  public void counter_$eq(int x$1) { throw null; }
       |  public static Person apply(java.lang.String name, int age, scala.math.Ordering<java.lang.Object> ord) { throw null; }
       |}
       |
       |// a.b.Person$ (a/b/Person.)
       |package a.b;
       |
       |public final class Person$ {
       |  public static final Person$ MODULE$ = null;
       |  public Person apply(java.lang.String name, int age, scala.math.Ordering<java.lang.Object> ord) { throw null; }
       |}
       |""".stripMargin,
  )

  check(
    "trait-and-generics",
    """|package a
       |
       |import java.util.{List => JList}
       |import scala.collection.mutable._
       |
       |trait Shape[T <: AnyRef] extends Serializable {
       |  def area: Double
       |  def describe(prefix: String = ""): String = prefix + area
       |  def items: JList[T]
       |  def map[U](f: T => U, rest: U*): Option[(T, U)]
       |  def +(other: Shape[T]): Shape[T]
       |  def withArray(xs: Array[Int], by: => Unit): Unit
       |}
       |
       |class Circle(val r: Double) extends Shape[String] with Ordered[Circle] {
       |  def area: Double = r * r
       |  def items: JList[String] = ???
       |  def map[U](f: String => U, rest: U*): Option[(String, U)] = None
       |  def +(other: Shape[String]): Shape[String] = this
       |  def withArray(xs: Array[Int], by: => Unit): Unit = ()
       |  def compare(that: Circle): Int = 0
       |}
       |""".stripMargin,
    """|// a.Shape (a/Shape#)
       |package a;
       |
       |import scala.collection.mutable.*;
       |
       |public interface Shape<T> extends java.io.Serializable {
       |  public abstract double area();
       |  public default java.lang.String describe(java.lang.String prefix) { throw null; }
       |  public abstract java.util.List<T> items();
       |  public abstract <U> scala.Option<scala.Tuple2<T, U>> map(scala.Function1<T, U> f, scala.collection.Seq<U> rest);
       |  public abstract Shape<T> $plus(Shape<T> other);
       |  public abstract void withArray(int[] xs, scala.Function0<scala.runtime.BoxedUnit> by);
       |}
       |
       |// a.Circle (a/Circle#)
       |package a;
       |
       |import scala.collection.mutable.*;
       |
       |public class Circle extends Shape<java.lang.String> implements Shape<java.lang.String>, scala.math.Ordered<Circle> {
       |  public Circle(double r) {}
       |  public double r() { throw null; }
       |  public double area() { throw null; }
       |  public java.util.List<java.lang.String> items() { throw null; }
       |  public <U> scala.Option<scala.Tuple2<java.lang.String, U>> map(scala.Function1<java.lang.String, U> f, scala.collection.Seq<U> rest) { throw null; }
       |  public Shape<java.lang.String> $plus(Shape<java.lang.String> other) { throw null; }
       |  public void withArray(int[] xs, scala.Function0<scala.runtime.BoxedUnit> by) { throw null; }
       |  public int compare(Circle that) { throw null; }
       |  public java.lang.String toString() { throw null; }
       |  public int hashCode() { throw null; }
       |  public boolean equals(java.lang.Object obj) { throw null; }
       |  public final java.lang.Class<? extends Circle> getClass() { throw null; }
       |  public final void notify() {}
       |  public final void notifyAll() {}
       |  public final void wait() throws java.lang.InterruptedException {}
       |  public final void wait(long timeoutMillis) throws java.lang.InterruptedException {}
       |  public final void wait(long timeoutMillis, int nanos) throws java.lang.InterruptedException {}
       |}
       |""".stripMargin,
  )

  check(
    "standalone-object-with-nested",
    """|package a
       |
       |object Utils {
       |  def twice(x: Int): Int = x * 2
       |  class Helper(val name: String)
       |  object Inner {
       |    val answer = 42
       |  }
       |}
       |""".stripMargin,
    """|// a.Utils (a/Utils#)
       |package a;
       |
       |public final class Utils {
       |  public static int twice(int x) { throw null; }
       |  public static class Helper {
       |    public Helper(java.lang.String name) {}
       |    public java.lang.String name() { throw null; }
       |  }
       |  public static final class Inner$ {
       |    public static final Inner$ MODULE$ = null;
       |    public int answer() { throw null; }
       |  }
       |}
       |
       |// a.Utils$ (a/Utils.)
       |package a;
       |
       |public final class Utils$ {
       |  public static final Utils$ MODULE$ = null;
       |  public int twice(int x) { throw null; }
       |}
       |""".stripMargin,
  )

  check(
    "scala3-syntax",
    """|package a
       |
       |class Counter(start: Int):
       |  def next(): Int = start + 1
       |  def default: Int = 0
       |""".stripMargin,
    """|// a.Counter (a/Counter#)
       |package a;
       |
       |public class Counter {
       |  public Counter(int start) {}
       |  public int next() { throw null; }
       |}
       |""".stripMargin,
  )

  check(
    "unknown-types-and-constructors",
    """|package a
       |package b
       |
       |class Foo(private val hidden: Int) extends Base with Other {
       |  def this() = this(1)
       |  def inferred = hidden.toString
       |  override def toString: String = "Foo"
       |  def equals(other: Foo): Boolean = true
       |}
       |""".stripMargin,
    """|// a.b.Foo (a/b/Foo#)
       |package a.b;
       |
       |import a.*;
       |
       |public class Foo extends Base implements Base, Other {
       |  public Foo(int hidden) {}
       |  public Foo() {}
       |  public UnknownScalaType inferred() { throw null; }
       |  public java.lang.String toString() { throw null; }
       |  public boolean equals(Foo other) { throw null; }
       |  public int hashCode() { throw null; }
       |  public boolean equals(java.lang.Object obj) { throw null; }
       |  public final java.lang.Class<? extends Foo> getClass() { throw null; }
       |  public final void notify() {}
       |  public final void notifyAll() {}
       |  public final void wait() throws java.lang.InterruptedException {}
       |  public final void wait(long timeoutMillis) throws java.lang.InterruptedException {}
       |  public final void wait(long timeoutMillis, int nanos) throws java.lang.InterruptedException {}
       |}
       |""".stripMargin,
  )

  check(
    "types-nested-in-object",
    """|package a
       |
       |object Outer {
       |  case class Inner(x: Int)
       |  def make: Inner = Inner(1)
       |}
       |""".stripMargin,
    """|// a.Outer (a/Outer#)
       |package a;
       |
       |public final class Outer {
       |  public static Outer.Inner make() { throw null; }
       |  public static class Inner implements scala.Product, java.io.Serializable {
       |    public Inner(int x) {}
       |    public int x() { throw null; }
       |  }
       |  public static final class Inner$ {
       |    public static final Inner$ MODULE$ = null;
       |    public Inner apply(int x) { throw null; }
       |  }
       |}
       |
       |// a.Outer$ (a/Outer.)
       |package a;
       |
       |public final class Outer$ {
       |  public static final Outer$ MODULE$ = null;
       |  public Outer.Inner make() { throw null; }
       |}
       |""".stripMargin,
  )

  test("parse-error") {
    val outlines =
      ScalaJavaOutlineGenerator.generate("A.scala", "package a\nclass Broken {")
    assertEquals(outlines, None)
  }

  test("no-classes") {
    val outlines = ScalaJavaOutlineGenerator.generate("A.scala", "package a")
    assertEquals(outlines, Some(Nil))
  }
}
