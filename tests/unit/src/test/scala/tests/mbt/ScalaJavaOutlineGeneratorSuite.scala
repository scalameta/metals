package tests.mbt

import java.net.URI

import scala.meta.internal.metals.BuildInfo
import scala.meta.internal.metals.mbt.ScalaJavaOutlineGenerator
import scala.meta.internal.metals.mbt.VirtualTextDocument
import scala.meta.pc.Language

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
        ScalaJavaOutlineGenerator
          .generate("A.scala", scala, BuildInfo.scala213)
          .getOrElse(Nil)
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
       |  public Person copy(java.lang.String name, int age, scala.math.Ordering<java.lang.Object> ord) { throw null; }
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
       |  public abstract <U> scala.Option<scala.Tuple2<T, U>> map(scala.Function1<T, U> f, scala.collection.immutable.Seq<U> rest);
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
       |  public <U> scala.Option<scala.Tuple2<java.lang.String, U>> map(scala.Function1<java.lang.String, U> f, scala.collection.immutable.Seq<U> rest) { throw null; }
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
       |    public Inner copy(int x) { throw null; }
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

  // Reserved only for type names in Java, unlike `default`.
  check(
    "contextual-keywords",
    """|package a
       |
       |class Foo {
       |  def record(`sealed`: Int): Int = 1
       |  def `var`: Int = 1
       |  def `sealed`: Int = 1
       |  def permits: Int = 1
       |  def `yield`: Int = 1
       |  def default: Int = 1
       |}
       |class record
       |""".stripMargin,
    """|// a.Foo (a/Foo#)
       |package a;
       |
       |public class Foo {
       |  public Foo() {}
       |  public int record(int sealed) { throw null; }
       |  public int var() { throw null; }
       |  public int sealed() { throw null; }
       |  public int permits() { throw null; }
       |  public int yield() { throw null; }
       |}
       |""".stripMargin,
  )

  check(
    "throws",
    """|package a
       |
       |import java.io.{IOException => IOE}
       |
       |trait Foo {
       |  @throws[IOE]("reason") @deprecated def one: Int
       |  @throws(classOf[IOE]) @scala.throws[Exception] def two(x: Int): Int = 1
       |}
       |class Bar @throws[IOE]() (x: Int) {
       |  @throws[IOE] def this() = this(1)
       |}
       |""".stripMargin,
    """|// a.Foo (a/Foo#)
       |package a;
       |
       |public interface Foo {
       |  public abstract int one() throws java.io.IOException;
       |  public default int two(int x) throws java.io.IOException, java.lang.Exception { throw null; }
       |}
       |
       |// a.Bar (a/Bar#)
       |package a;
       |
       |public class Bar {
       |  public Bar(int x) throws java.io.IOException {}
       |  public Bar() throws java.io.IOException {}
       |}
       |""".stripMargin,
  )

  // Imports are only visible after them, unlike definitions.
  check(
    "import-order",
    """|package a
       |
       |class Before {
       |  def values: Set[Int] = ???
       |  def after: After = ???
       |}
       |object Split {
       |  def early: Set[Int] = ???
       |}
       |import scala.collection.mutable.Set
       |import b._
       |class After {
       |  def values: Set[Int] = ???
       |}
       |case class Split(late: Set[Int])
       |""".stripMargin,
    """|// a.Before (a/Before#)
       |package a;
       |
       |public class Before {
       |  public Before() {}
       |  public scala.collection.immutable.Set<java.lang.Object> values() { throw null; }
       |  public After after() { throw null; }
       |}
       |
       |// a.After (a/After#)
       |package a;
       |
       |import b.*;
       |
       |public class After {
       |  public After() {}
       |  public scala.collection.mutable.Set<java.lang.Object> values() { throw null; }
       |}
       |
       |// a.Split (a/Split#)
       |package a;
       |
       |import b.*;
       |
       |public class Split implements scala.Product, java.io.Serializable {
       |  public Split(scala.collection.mutable.Set<java.lang.Object> late) {}
       |  public scala.collection.mutable.Set<java.lang.Object> late() { throw null; }
       |  public Split copy(scala.collection.mutable.Set<java.lang.Object> late) { throw null; }
       |  public static scala.collection.immutable.Set<java.lang.Object> early() { throw null; }
       |  public static Split apply(scala.collection.mutable.Set<java.lang.Object> late) { throw null; }
       |}
       |
       |// a.Split$ (a/Split.)
       |package a;
       |
       |import b.*;
       |
       |public final class Split$ {
       |  public static final Split$ MODULE$ = null;
       |  public scala.collection.immutable.Set<java.lang.Object> early() { throw null; }
       |  public Split apply(scala.collection.mutable.Set<java.lang.Object> late) { throw null; }
       |}
       |""".stripMargin,
  )

  check(
    "template-imports",
    """|package a
       |
       |class Foo[T](x: List[T]) {
       |  def before: List[T] = ???
       |  import java.util.List
       |  import b._
       |  def this(x: List[T], y: Int) = this(???)
       |  def after: List[T] = ???
       |  class Inner { def inner: List[T] = ??? }
       |}
       |trait Bar {
       |  import java.util.{List => JList}
       |  def bar: JList[String]
       |}
       |object Baz {
       |  import java.util.List
       |  def baz: List[Nested] = ???
       |  class Nested { def nested: List[String] = ??? }
       |}
       |""".stripMargin,
    """|// a.Foo (a/Foo#)
       |package a;
       |
       |import b.*;
       |
       |public class Foo<T> {
       |  public Foo(scala.collection.immutable.List<T> x) {}
       |  public Foo(java.util.List<T> x, int y) {}
       |  public scala.collection.immutable.List<T> before() { throw null; }
       |  public java.util.List<T> after() { throw null; }
       |  public class Inner {
       |    public Inner() {}
       |    public java.util.List<T> inner() { throw null; }
       |  }
       |}
       |
       |// a.Bar (a/Bar#)
       |package a;
       |
       |public interface Bar {
       |  public abstract java.util.List<java.lang.String> bar();
       |}
       |
       |// a.Baz (a/Baz#)
       |package a;
       |
       |public final class Baz {
       |  public static java.util.List<Baz.Nested> baz() { throw null; }
       |  public static class Nested {
       |    public Nested() {}
       |    public java.util.List<java.lang.String> nested() { throw null; }
       |  }
       |}
       |
       |// a.Baz$ (a/Baz.)
       |package a;
       |
       |public final class Baz$ {
       |  public static final Baz$ MODULE$ = null;
       |  public java.util.List<Baz.Nested> baz() { throw null; }
       |}
       |""".stripMargin,
  )

  // Checked with javap on compiled classes.
  check(
    "object-and-product-members-without-forwarders",
    """|package a
       |
       |class Foo
       |object Foo {
       |  def ok: Int = 1
       |  def wait(x: String): Int = 1
       |  def productPrefix(x: Int): Int = 1
       |}
       |case class Bar()
       |object Bar {
       |  def productPrefix(x: Int): Int = 1
       |}
       |""".stripMargin,
    """|// a.Foo (a/Foo#)
       |package a;
       |
       |public class Foo {
       |  public Foo() {}
       |  public static int ok() { throw null; }
       |  public static int productPrefix(int x) { throw null; }
       |}
       |
       |// a.Foo$ (a/Foo.)
       |package a;
       |
       |public final class Foo$ {
       |  public static final Foo$ MODULE$ = null;
       |  public int ok() { throw null; }
       |  public int wait(java.lang.String x) { throw null; }
       |  public int productPrefix(int x) { throw null; }
       |}
       |
       |// a.Bar (a/Bar#)
       |package a;
       |
       |public class Bar implements scala.Product, java.io.Serializable {
       |  public Bar() {}
       |  public Bar copy() { throw null; }
       |  public static Bar apply() { throw null; }
       |}
       |
       |// a.Bar$ (a/Bar.)
       |package a;
       |
       |public final class Bar$ {
       |  public static final Bar$ MODULE$ = null;
       |  public int productPrefix(int x) { throw null; }
       |  public Bar apply() { throw null; }
       |}
       |""".stripMargin,
  )

  // Checked with javap on compiled classes.
  check(
    "trait-with-companion",
    """|package a
       |
       |trait Factory {
       |  def own: Int
       |}
       |object Factory {
       |  def make(): Factory = ???
       |  def own(x: Int): Int = 1
       |  def wait(x: String): Int = 1
       |  private def hidden: Int = 1
       |  class Nested
       |}
       |""".stripMargin,
    """|// a.Factory (a/Factory#)
       |package a;
       |
       |public interface Factory {
       |  public abstract int own();
       |  public static Factory make() { throw null; }
       |  public static class Nested {
       |    public Nested() {}
       |  }
       |}
       |
       |// a.Factory$ (a/Factory.)
       |package a;
       |
       |public final class Factory$ {
       |  public static final Factory$ MODULE$ = null;
       |  public Factory make() { throw null; }
       |  public int own(int x) { throw null; }
       |  public int wait(java.lang.String x) { throw null; }
       |}
       |""".stripMargin,
  )

  check(
    "qualified-scala-types",
    """|package a
       |
       |trait Foo extends scala.AnyRef {
       |  def primitive(x: scala.Int): _root_.scala.Long
       |  def unit(x: scala.Unit): scala.Unit
       |  def array(x: scala.Array[scala.Int]): _root_.scala.Array[scala.Array[String]]
       |  def alias(x: scala.Any): scala.List[scala.Int]
       |  def seq: scala.Seq[scala.Int]
       |  def other: scala.Function1[String, scala.concurrent.Future[String]]
       |  def unrelated(x: other.Int): other.Array[String]
       |}
       |""".stripMargin,
    """|// a.Foo (a/Foo#)
       |package a;
       |
       |public interface Foo {
       |  public abstract long primitive(int x);
       |  public abstract void unit(scala.runtime.BoxedUnit x);
       |  public abstract java.lang.String[][] array(int[] x);
       |  public abstract scala.collection.immutable.List<java.lang.Object> alias(java.lang.Object x);
       |  public abstract scala.collection.immutable.Seq<java.lang.Object> seq();
       |  public abstract scala.Function1<java.lang.String, scala.concurrent.Future<java.lang.String>> other();
       |  public abstract other.Array<java.lang.String> unrelated(other.Int x);
       |}
       |""".stripMargin,
  )

  check(
    "wildcard-imports-over-default-types",
    """|package a
       |
       |trait Before { def list: List[String] }
       |import java.util._
       |trait Java {
       |  def list: List[String]
       |  def option: Option[String]
       |  def string(x: Int): String
       |}
       |trait Mutable {
       |  import scala.collection.mutable
       |  import mutable.{Set => MSet, _}
       |  def seq: Seq[String]
       |  def set: Set[String]
       |}
       |package b {
       |  import scala.collection.mutable.Map
       |  import other._
       |  class Vector
       |  trait Defined {
       |    def map: Map[String, String]
       |    def vector: Vector
       |  }
       |}
       |package c {
       |  import java.util.{List => _, Set => JSet, _}
       |  trait Hidden { def set: JSet[String] }
       |}
       |""".stripMargin,
    """|// a.b.Vector (a/b/Vector#)
       |package a.b;
       |
       |import java.util.*;
       |import a.*;
       |import other.*;
       |
       |public class Vector {
       |  public Vector() {}
       |}
       |
       |// a.b.Defined (a/b/Defined#)
       |package a.b;
       |
       |import java.util.*;
       |import a.*;
       |import other.*;
       |
       |public interface Defined {
       |  public abstract scala.collection.mutable.Map<java.lang.String, java.lang.String> map();
       |  public abstract Vector vector();
       |}
       |
       |// a.c.Hidden (a/c/Hidden#)
       |package a.c;
       |
       |import java.util.*;
       |import a.*;
       |
       |public interface Hidden {
       |  public abstract java.util.Set<java.lang.String> set();
       |}
       |
       |// a.Before (a/Before#)
       |package a;
       |
       |public interface Before {
       |  public abstract scala.collection.immutable.List<java.lang.String> list();
       |}
       |
       |// a.Java (a/Java#)
       |package a;
       |
       |import java.util.*;
       |
       |public interface Java {
       |  public abstract java.util.List<java.lang.String> list();
       |  public abstract scala.Option<java.lang.String> option();
       |  public abstract java.lang.String string(int x);
       |}
       |
       |// a.Mutable (a/Mutable#)
       |package a;
       |
       |import java.util.*;
       |import scala.collection.mutable.*;
       |
       |public interface Mutable {
       |  public abstract scala.collection.mutable.Seq<java.lang.String> seq();
       |  public abstract java.util.Set<java.lang.String> set();
       |}
       |""".stripMargin,
  )

  check(
    "nested-wildcard-imports",
    """|package a
       |import java.util._
       |trait Foo {
       |  def outer: Set[String]
       |  import scala.collection.immutable._
       |  def inner: Set[String]
       |  def onlyOuter: Iterator[String]
       |}
       |trait Explicit {
       |  import java.util.Set
       |  import scala.collection.immutable._
       |  def explicit: Set[String]
       |}
       |trait Defined {
       |  trait Set[T]
       |  import scala.collection.immutable._
       |  def defined: Set[String]
       |}
       |trait TypeParam[Set] {
       |  import scala.collection.immutable._
       |  def param: Set
       |}
       |""".stripMargin,
    """|// a.Foo (a/Foo#)
       |package a;
       |
       |import java.util.*;
       |import scala.collection.immutable.*;
       |
       |public interface Foo {
       |  public abstract java.util.Set<java.lang.String> outer();
       |  public abstract scala.collection.immutable.Set<java.lang.String> inner();
       |  public abstract java.util.Iterator<java.lang.String> onlyOuter();
       |}
       |
       |// a.Explicit (a/Explicit#)
       |package a;
       |
       |import java.util.*;
       |import scala.collection.immutable.*;
       |
       |public interface Explicit {
       |  public abstract java.util.Set<java.lang.String> explicit();
       |}
       |
       |// a.Defined (a/Defined#)
       |package a;
       |
       |import java.util.*;
       |import scala.collection.immutable.*;
       |
       |public interface Defined {
       |  public abstract Set<java.lang.String> defined();
       |  public interface Set<T> {
       |  }
       |}
       |
       |// a.TypeParam (a/TypeParam#)
       |package a;
       |
       |import java.util.*;
       |import scala.collection.immutable.*;
       |
       |public interface TypeParam<Set> {
       |  public abstract Set param();
       |}
       |""".stripMargin,
  )

  check(
    "hidden-wildcard-imports",
    """|import java.util.{List => _, Set => JSet, _}
       |trait Foo {
       |  def list: List[String]
       |  def set: Set[String]
       |  def javaSet: JSet[String]
       |  def map: Map[String, String]
       |}
       |""".stripMargin,
    """|// Foo (_empty_/Foo#)
       |import java.util.*;
       |
       |public interface Foo {
       |  public abstract scala.collection.immutable.List<java.lang.String> list();
       |  public abstract scala.collection.immutable.Set<java.lang.String> set();
       |  public abstract java.util.Set<java.lang.String> javaSet();
       |  public abstract java.util.Map<java.lang.String, java.lang.String> map();
       |}
       |""".stripMargin,
  )

  // The expected methods were checked with javap on compiled classes.
  for {
    (scalaVersion, onlyScala3) <- List(
      BuildInfo.scala212 -> false,
      BuildInfo.scala213 -> false,
      BuildInfo.scala3 -> true,
    )
  } test(s"case-class-copy-$scalaVersion") {
    val outlines = ScalaJavaOutlineGenerator
      .generate(
        "A.scala",
        """|case class Plain[T](x: T, y: Int)
           |case class Curried(x: Int)(val y: String)
           |case class PrivatePackage private[a] (x: Int)
           |case class Protected protected (x: Int)
           |case class Private private (x: Int)
           |case class ByName(x: Int)(y: => String)
           |case class Overload(x: Int) { private def copy(y: String): Int = 1 }
           |case class ValCopy(x: Int) { private val copy: Int = 1 }
           |case class ParamCopy(private val copy: Int)
           |case class Same(x: Int) { private def copy(y: Int): Int = 1 }
           |case class Varargs(x: Int*)
           |abstract case class Abstract(x: Int)
           |""".stripMargin,
        scalaVersion,
      )
      .getOrElse(Nil)
    val obtained = outlines
      .flatMap(_.text.linesIterator)
      .filter(_.contains(" copy("))
      .map(_.trim.stripPrefix("public ").stripSuffix(" { throw null; }"))
    val always = List(
      "<T> Plain<T> copy(T x, int y)",
      "Curried copy(int x, java.lang.String y)",
      "PrivatePackage copy(int x)",
      "Protected copy(int x)",
    )
    val expected =
      if (onlyScala3)
        always ++ List(
          "ByName copy(int x, scala.Function0<java.lang.String> y)",
          "Overload copy(int x)",
          "ValCopy copy(int x)",
          "ParamCopy copy(int copy)",
        )
      else always :+ "Private copy(int x)"
    assertNoDiff(obtained.mkString("\n"), expected.mkString("\n"))
  }

  test("enums") {
    val outlines = ScalaJavaOutlineGenerator
      .generate(
        "A.scala",
        """|package a
           |enum Planet(val mass: Double) extends Named {
           |  case Earth extends Planet(1.0)
           |  case Mars, Venus
           |  def twice: Double = mass * 2
           |}
           |object Planet {
           |  def first: Planet = Earth
           |}
           |enum Opt[+T] {
           |  case Full(x: T)
           |  case Empty
           |}
           |enum Level extends java.lang.Enum[Level] {
           |  case Low, High
           |  def next: Level = High
           |}
           |object Holder {
           |  enum Nested { case A }
           |}
           |""".stripMargin,
        "3.3.6",
      )
      .getOrElse(Nil)
    val origins = for {
      outline <- outlines
      lines = outline.text.linesIterator.toVector
      (line, position) <- outline.origins
      if lines(line).endsWith("= null;") || lines(line).endsWith(",")
    } yield position.text
    assertEquals(
      origins.toSet,
      Set("Planet", "Earth", "Mars", "Venus", "Opt", "Full", "Empty") ++
        Set("Level", "Low", "High", "Holder", "Nested", "A"),
    )
    // Methods of `Object`, see `objectMethods`
    val ignored = Set("toString", "hashCode", "equals", "getClass") ++
      Set("notify", "notifyAll", "wait")
    assertNoDiff(
      outlines
        .flatMap(_.text.linesIterator)
        .filterNot(line =>
          line.isEmpty || ignored.exists(name => line.contains(s" $name("))
        )
        .mkString("\n"),
      """|package a;
         |public abstract class Planet extends Named implements Named, scala.reflect.Enum {
         |  private Planet(double mass) {}
         |  public double mass() { throw null; }
         |  public double twice() { throw null; }
         |  public static Planet[] values() { throw null; }
         |  public static Planet valueOf(java.lang.String x$1) { throw null; }
         |  public static Planet fromOrdinal(int ordinal) { throw null; }
         |  public static Planet first() { throw null; }
         |}
         |package a;
         |public final class Planet$ {
         |  public static final Planet$ MODULE$ = null;
         |  public static final Planet Earth = null;
         |  public static final Planet Mars = null;
         |  public static final Planet Venus = null;
         |  public Planet[] values() { throw null; }
         |  public Planet valueOf(java.lang.String x$1) { throw null; }
         |  public Planet fromOrdinal(int ordinal) { throw null; }
         |  public Planet first() { throw null; }
         |}
         |package a;
         |public abstract class Opt<T> implements scala.reflect.Enum {
         |  private Opt() {}
         |  public static Opt<?> fromOrdinal(int ordinal) { throw null; }
         |  public static class Full<T> extends Opt<T> implements Opt<T>, scala.Product, java.io.Serializable {
         |    private Full(T x) {}
         |    public T x() { throw null; }
         |    public <T> Full<T> copy(T x) { throw null; }
         |    public static <T> Full<T> apply(T x) { throw null; }
         |  }
         |  public static final class Full$ {
         |    public static final Full$ MODULE$ = null;
         |    public <T> Full<T> apply(T x) { throw null; }
         |  }
         |}
         |package a;
         |public final class Opt$ {
         |  public static final Opt$ MODULE$ = null;
         |  public static final Opt<scala.runtime.Nothing$> Empty = null;
         |  public Opt<?> fromOrdinal(int ordinal) { throw null; }
         |}
         |package a;
         |public enum Level implements scala.reflect.Enum {
         |  Low,
         |  High,
         |  ;
         |  public Level next() { throw null; }
         |  public static Level fromOrdinal(int ordinal) { throw null; }
         |}
         |package a;
         |public final class Level$ {
         |  public static final Level$ MODULE$ = null;
         |  public static final Level Low = null;
         |  public static final Level High = null;
         |  public Level[] values() { throw null; }
         |  public Level valueOf(java.lang.String x$1) { throw null; }
         |  public Level fromOrdinal(int ordinal) { throw null; }
         |}
         |package a;
         |public final class Holder {
         |  public static abstract class Nested implements scala.reflect.Enum {
         |    private Nested() {}
         |    public static Nested[] values() { throw null; }
         |    public static Nested valueOf(java.lang.String x$1) { throw null; }
         |    public static Nested fromOrdinal(int ordinal) { throw null; }
         |  }
         |  public static final class Nested$ {
         |    public static final Nested$ MODULE$ = null;
         |    public static final Nested A = null;
         |    public Nested[] values() { throw null; }
         |    public Nested valueOf(java.lang.String x$1) { throw null; }
         |    public Nested fromOrdinal(int ordinal) { throw null; }
         |  }
         |}
         |package a;
         |public final class Holder$ {
         |  public static final Holder$ MODULE$ = null;
         |}
         |""".stripMargin,
    )
  }

  // The expected fields were checked with javap on compiled classes.
  test("enum-type-parameter-bounds") {
    val outlines = ScalaJavaOutlineGenerator
      .generate(
        "A.scala",
        """|package a
           |class Animal
           |class Cat extends Animal
           |enum Co[+T >: Cat] { case A }
           |enum Contra[-T <: Animal] { case A, B }
           |enum Free[+T, -U] { case A }
           |enum Mixed[+T >: Cat <: Animal, -U >: Cat <: Animal] { case A }
           |enum Prim[+T >: Int] { case A }
           |enum Gen[+T >: List[String]] { case A }
           |""".stripMargin,
        "3.3.6",
      )
      .getOrElse(Nil)
    assertNoDiff(
      outlines
        .flatMap(_.text.linesIterator)
        .filter(line => line.endsWith("= null;") && !line.contains("MODULE$"))
        .map(_.trim)
        .mkString("\n"),
      """|public static final Co<Cat> A = null;
         |public static final Contra<Animal> A = null;
         |public static final Contra<Animal> B = null;
         |public static final Free<scala.runtime.Nothing$, java.lang.Object> A = null;
         |public static final Mixed<Cat, Animal> A = null;
         |public static final Prim<java.lang.Object> A = null;
         |public static final Gen<scala.collection.immutable.List<java.lang.String>> A = null;
         |""".stripMargin,
    )
  }

  // The expected classes were checked with javap on compiled classes.
  test("enum-case-type-parameters") {
    val outlines = ScalaJavaOutlineGenerator
      .generate(
        "A.scala",
        """|package a
           |enum E[T] {
           |  case Param(x: T) extends E[Int]
           |  case Parent(x: Int) extends E[T]
           |  case Deep(f: String => List[T]) extends E[Int]
           |  case InArg() extends E[List[T]]
           |  case Second(x: Int)(y: T) extends E[Int]
           |  case InMixin(x: Int) extends E[Int] with Mixin[T]
           |  case Fixed(x: Int) extends E[Int]
           |  case Qualified(x: Other.T) extends E[Int]
           |  case Projected(x: Outer#T) extends E[Int]
           |  case Own[U](x: U) extends E[U]
           |}
           |enum Two[+A, B <: String] {
           |  case Left(a: A) extends Two[A, String]
           |  case None(a: Int) extends Two[Int, String]
           |}
           |""".stripMargin,
        "3.3.6",
      )
      .getOrElse(Nil)
    assertNoDiff(
      outlines
        .flatMap(_.text.linesIterator)
        .filter(line =>
          line.contains("static class") || line.contains(" static ") &&
            line.contains(" apply(")
        )
        .map(_.trim.replaceAll(" (implements .*|\\{ throw null; \\})$", ""))
        .mkString("\n"),
      """|public static class Param<T> extends E<java.lang.Object>
         |public static <T> Param<T> apply(T x)
         |public static class Parent<T> extends E<T>
         |public static <T> Parent<T> apply(int x)
         |public static class Deep<T> extends E<java.lang.Object>
         |public static <T> Deep<T> apply(scala.Function1<java.lang.String, scala.collection.immutable.List<T>> f)
         |public static class InArg<T> extends E<scala.collection.immutable.List<T>>
         |public static <T> InArg<T> apply()
         |public static class Second<T> extends E<java.lang.Object>
         |public static <T> Second<T> apply(int x, T y)
         |public static class InMixin<T> extends E<java.lang.Object>
         |public static <T> InMixin<T> apply(int x)
         |public static class Fixed extends E<java.lang.Object>
         |public static Fixed apply(int x)
         |public static class Qualified extends E<java.lang.Object>
         |public static Qualified apply(Other.T x)
         |public static class Projected extends E<java.lang.Object>
         |public static Projected apply(Outer.T x)
         |public static class Own<U> extends E<U>
         |public static <U> Own<U> apply(U x)
         |public static class Left<A, B extends java.lang.String> extends Two<A, java.lang.String>
         |public static <A, B extends java.lang.String> Left<A, B> apply(A a)
         |public static class None extends Two<java.lang.Object, java.lang.String>
         |public static None apply(int a)
         |""".stripMargin,
    )
  }

  test("parse-error") {
    val outlines =
      ScalaJavaOutlineGenerator.generate(
        "A.scala",
        "package a\nclass Broken {",
        BuildInfo.scala213,
      )
    assertEquals(outlines, None)
  }

  test("no-classes") {
    val outlines = ScalaJavaOutlineGenerator.generate(
      "A.scala",
      "package a",
      BuildInfo.scala213,
    )
    assertEquals(outlines, Some(Nil))
  }

  test("binary-name-without-package") {
    def binaryName(symbol: String) =
      VirtualTextDocument(
        URI.create("file:///Foo.java"),
        Language.JAVA,
        "",
        Seq("_empty_/"),
        Seq(symbol),
      ).binaryName()
    assertEquals(binaryName("_empty_/Foo#"), "Foo")
    assertEquals(binaryName("_empty_/Foo."), "Foo$")
    assertEquals(binaryName("a/b/Foo#"), "a.b.Foo")
  }
}
