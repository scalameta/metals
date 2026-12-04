package tests

import scala.concurrent.Future

import scala.meta.internal.metals.BuildInfo as V
import scala.meta.internal.metals.InitializationOptions
import scala.meta.internal.metals.config.DefinitionIndexStrategy

import munit.Location

class CompletionLspSuite extends BaseCompletionLspSuite("completion") {

  override def munitIgnore: Boolean = isWindows

  override def initializationOptions: Option[InitializationOptions] = Some(
    InitializationOptions.Default.copy(
      definitionIndexStrategy = Some(DefinitionIndexStrategy.sources.value)
    )
  )

  test("basic-213") {
    basicTest(V.scala213)
  }

  test("workspace".flaky) {
    cleanWorkspace()
    for {
      _ <- initialize(
        """/metals.json
          |{
          |  "b": {},
          |  "c": {},
          |  "a": { "dependsOn": ["c"] }
          |}
          |/b/src/main/scala/b/DefinedInB.scala
          |package b
          |object DefinedInB {
          |}
          |/c/src/main/scala/c/DefinedInC.scala
          |package c
          |object DefinedInC {
          |}
          |/a/src/main/scala/a/DefinedInA.scala
          |package a
          |object Outer {
          |  class DefinedInA
          |}
          |/a/src/main/scala/a/A.scala
          |package a
          |object Main {
          |  // @@
          |}
          |""".stripMargin
      )
      _ <- server.didOpen("a/src/main/scala/a/A.scala")
      _ = assertNoDiagnostics()
      _ <- assertCompletion(
        "DefinedIn@@",
        """|DefinedInA - a.Outer
           |DefinedInC - c
           |""".stripMargin,
      )
    } yield ()
  }

  def checkPlugin(
      name: String,
      compilerPlugins: String,
      extra: => Future[Unit] = Future.successful(()),
  )(implicit loc: Location): Unit =
    test(name) {
      for {
        _ <- initialize(
          s"""/metals.json
             |{
             |  "a": {
             |    "compilerPlugins": [
             |      $compilerPlugins
             |    ]
             |  }
             |}
             |/a/src/main/scala/a/A.scala
             |package a
             |
             |object Main {
             |  // @@
             |}
             |""".stripMargin
        )
        _ <- server.didOpen("a/src/main/scala/a/A.scala")
        _ = assertNoDiagnostics()
        _ <- assertCompletion(
          """
            |import scala.concurrent.DelayedLazyVal
            |
            |locally {
            |  val x = 2
            |  DelayedLazyVal@@
            |  val y = 1
            |}
            |""".stripMargin,
          """|DelayedLazyVal - scala.concurrent
             |""".stripMargin,
        )
        _ <- extra
      } yield ()
    }

  checkPlugin(
    "empty",
    "",
  )

  // FIXME(gabro): the tests don't pass with 2.12.10, although the plugins seem to work fine when
  // tested manually
  // It's also not published for 2.13
  if (
    BuildInfo.scalaVersion != "2.12.10" && !BuildInfo.scalaVersion.startsWith(
      "2.13"
    )
  ) {
    checkPlugin(
      "kind-projector",
      """
        |"org.spire-math::kind-projector:0.9.8"
        |""".stripMargin,
      for {
        _ <- assertCompletion(
          """|def baz[F[_], A]: F[A] = ???
             |baz[Either[Int, ?], String].fold@@
             |""".stripMargin,
          "fold[C](fa: Int => C, fb: String => C): C",
        )
      } yield (),
    )

    checkPlugin(
      "better-monadic-for",
      """|
         |"com.olegpy::better-monadic-for:0.3.0"
         |""".stripMargin,
      for {
        _ <- assertCompletion(
          """|  for (implicit0(x: String) <- Option(""))
             |    implicitly[String].toCharArr@@
             |""".stripMargin,
          """|toCharArray(): Array[Char]
             |""".stripMargin,
        )
      } yield (),
    )
  }

  test("symbol-prefixes") {
    cleanWorkspace()
    for {
      _ <- initialize(
        """/metals.json
          |{
          |  "a": {}
          |}
          |/a/src/main/scala/a/A.scala
          |package a
          |
          |abstract class Base {
          |  def set: scala.collection.mutable.Set[Int]
          |  def list: java.util.List[Int]
          |  def failure: scala.util.Failure[Int]
          |}
          |object Main extends Base {
          |  // @@
          |}
          |""".stripMargin
      )
      _ <- assertCompletion(
        "override def set@@",
        """|def set: mutable.Set[Int]
           |""".stripMargin,
        includeDetail = false,
      )
      _ <- assertCompletion(
        "override def list@@",
        """|def list: ju.List[Int]
           |""".stripMargin,
        includeDetail = false,
      )
      _ <- assertCompletion(
        "override def failure@@",
        """|def failure: Failure[Int]
           |""".stripMargin,
        includeDetail = false,
      )
      _ <- server.didChangeConfiguration(
        """{
          |  "symbol-prefixes": {
          |    "scala/util/": "u"
          |  }
          |}
          |""".stripMargin
      )
      // The new config has been picked up.
      _ <- assertCompletion(
        "override def failure@@",
        """|def failure: u.Failure[Int]
           |""".stripMargin,
        includeDetail = false,
      )
      // The default settings are no longer enabled.
      _ <- assertCompletion(
        "override def set@@",
        """|def set: mutable.Set[Int]
           |""".stripMargin,
        includeDetail = false,
      )
      _ <- assertCompletion(
        "override def list@@",
        """|def list: java.util.List[Int]
           |""".stripMargin,
        includeDetail = false,
      )
    } yield ()
  }

  test("rambo".flaky) {
    cleanWorkspace()
    for {
      _ <- initialize(
        """|/a/src/main/scala/a/A.scala
           |object Main extends App {
           |  // @@
           |}
           |""".stripMargin,
        expectError = true,
      )
      _ <- assertCompletion(
        "Properties@@",
        // Assert both JDK and scala-library are indexed.
        """|Properties - java.util
           |Properties - scala.util
           |""".stripMargin,
        filter = _.startsWith("Properties -"),
      )
    } yield ()
  }

  test("with-exclusions") {
    cleanWorkspace()
    for {
      _ <- initialize(
        """/metals.json
          |{
          |  "a": {}
          |}
          |/a/src/main/scala/a/A.scala
          |package a
          |
          |object Main {
          |  // @@
          |}
          |""".stripMargin
      )
      _ <- assertCompletion(
        "Duration@@",
        """|Duration - java.time
           |Duration - javax.xml.datatype
           |Duration - scala.concurrent.duration
           |DurationConversions - scala.concurrent.duration
           |DurationConverters - scala.jdk
           |DurationConverters - scala.jdk.javaapi
           |DurationDouble - scala.concurrent.duration.package
           |DurationDouble - scala.concurrent.duration.package
           |DurationInt - scala.concurrent.duration.package
           |DurationInt - scala.concurrent.duration.package
           |DurationIsOrdered - scala.concurrent.duration.Duration
           |DurationLong - scala.concurrent.duration.package
           |DurationLong - scala.concurrent.duration.package
           |FiniteDuration - scala.concurrent.duration
           |FiniteDurationIsOrdered - scala.concurrent.duration.FiniteDuration
           |JavaDurationOps - scala.jdk.DurationConverters
           |JavaDurationOps - scala.jdk.DurationConverters
           |ScalaDurationOps - scala.jdk.DurationConverters
           |ScalaDurationOps - scala.jdk.DurationConverters""".stripMargin,
        includeDetail = false,
      )
      _ <- server.didChangeConfiguration(
        """{
          |  "excluded-packages": [
          |    "scala.concurrent"
          |  ]
          |}
          |""".stripMargin
      )
      // The new config has been picked up and all `scala.concurrent` are no longer suggested
      _ <- assertCompletion(
        "Duration@@",
        """|Duration - java.time
           |Duration - javax.xml.datatype
           |DurationConverters - scala.jdk
           |DurationConverters - scala.jdk.javaapi
           |JavaDurationOps - scala.jdk.DurationConverters
           |JavaDurationOps - scala.jdk.DurationConverters
           |ScalaDurationOps - scala.jdk.DurationConverters
           |ScalaDurationOps - scala.jdk.DurationConverters
           |""".stripMargin,
        includeDetail = false,
      )
    } yield ()
  }

  test("symbolic-name") {
    cleanWorkspace()
    for {
      _ <- initialize(
        """/metals.json
          |{
          |  "a": {}
          |}
          |/a/src/main/scala/a/A.scala
          |package a
          |
          |abstract class Base {
          |  /**
          |    * Some documentation
          |    */
          |  type !![A, B] = A with B
          |}
          |object Main extends Base {
          |  // @@
          |}
          |""".stripMargin
      )
      _ <- assertCompletionItemResolve(
        "val x = List(1).:::@@",
        expectedLabel = ":::[B >: Int](prefix: List[B]): List[B]",
        expectedDoc = Some(
          """|Adds the elements of a given list in front of this list.
             |
             |Example:
             |
             |```
             |List(1, 2) ::: List(3, 4) = List(3, 4).:::(List(1, 2)) = List(1, 2, 3, 4)
             |```
             |**Parameters**
             |- `prefix`: The list elements to prepend.
             |
             |**Returns:** a list resulting from the concatenation of the given
             |   list `prefix` and this list.
             |""".stripMargin
        ),
      )
      _ <- assertCompletionItemResolve(
        "val x: !!@@",
        expectedLabel = "!!",
        expectedDoc = Some("Some documentation"),
      )
    } yield ()
  }

  test("java") {
    cleanWorkspace()
    for {
      _ <- initialize(
        """/metals.json
          |{
          |  "a": {}
          |}
          |/a/src/main/java/a/A.java
          |package a;
          |
          |public class A {
          |  String name = "";
          |}
          |/a/src/main/java/a/B.java
          |package a;
          |
          |public class B {
          |  A a = new A();
          |  public void main(){
          |    // @@
          |  }
          |}
          |""".stripMargin
      )
      _ <- server.didSave("a/src/main/java/a/B.java")
      _ <- assertCompletion(
        "a.n@@",
        """|name java.lang.String
           |notify() void
           |notifyAll() void
           |""".stripMargin,
        filename = Some("a/src/main/java/a/B.java"),
      )
    } yield ()
  }

  test("java-resolve") {
    cleanWorkspace()
    for {
      _ <- initialize(
        """/metals.json
          |{
          |  "a": {}
          |}
          |/a/src/main/java/a/A.java
          |package a;
          |
          |public class A {
          |  /** The name of this A. */
          |  String name = "";
          |}
          |/a/src/main/java/a/B.java
          |package a;
          |
          |public class B {
          |  A a = new A();
          |  public void main(){
          |    // @@
          |  }
          |}
          |""".stripMargin
      )
      _ <- server.didSave("a/src/main/java/a/B.java")
      _ <- assertCompletionItemResolve(
        "a.nam@@",
        expectedLabel = "name",
        expectedDoc = Some("The name of this A."),
        filename = Some("a/src/main/java/a/B.java"),
      )
    } yield ()
  }

  test("java-resolve-package-named-local") {
    cleanWorkspace()
    for {
      _ <- initialize(
        """/metals.json
          |{
          |  "a": {}
          |}
          |/a/src/main/java/a/A.java
          |package local;
          |
          |public class A {
          |  /** The name of this A. */
          |  String name = "";
          |}
          |/a/src/main/java/a/B.java
          |package local;
          |
          |public class B {
          |  A a = new A();
          |  public void main(){
          |    // @@
          |  }
          |}
          |""".stripMargin
      )
      _ <- server.didSave("a/src/main/java/a/B.java")
      _ <- assertCompletionItemResolve(
        "a.nam@@",
        expectedLabel = "name",
        expectedDoc = Some("The name of this A."),
        filename = Some("a/src/main/java/a/B.java"),
      )
    } yield ()
  }

  // Override completions for Java raw types, see
  // https://github.com/scalameta/metals/issues/2554
  private def rawTypeLayout(naivetyBody: String): String =
    s"""/metals.json
       |{
       |  "a": { "scalaVersion": "${V.scala213}" }
       |}
       |/a/src/main/java/example/Recursive.java
       |package example;
       |public interface Recursive<T extends Recursive> {}
       |/a/src/main/java/example/Bounded.java
       |package example;
       |public interface Bounded<T extends Number> {}
       |/a/src/main/java/example/Box.java
       |package example;
       |public interface Box<T> {}
       |/a/src/main/java/example/Pair.java
       |package example;
       |public interface Pair<A, B> {}
       |/a/src/main/java/example/IllConceived.java
       |package example;
       |public interface IllConceived {
       |  public void impossible(Recursive iDontEven);
       |  public void bounded(Bounded usesRaw);
       |  public void box(Box b);
       |  public void pair(Pair p);
       |  public Box makeBox();
       |}
       |/a/src/main/scala/example/Naivety.scala
       |package example
       |class Naivety extends IllConceived {
       |$naivetyBody
       |}
       |""".stripMargin

  private val naivetyFile = "a/src/main/scala/example/Naivety.scala"

  test("java-raw-type-override") {
    cleanWorkspace()
    def assertStub(query: String, member: String, stub: String) =
      assertCompletionEdit(
        query,
        s"""|package example
            |class Naivety extends IllConceived {
            |  $stub
            |}
            |""".stripMargin,
        filenameOpt = Some(naivetyFile),
        filter = _.contains(member),
      )
    for {
      _ <- initialize(rawTypeLayout("  // @@"))
      _ <- server.didOpen(naivetyFile)
      // a recursive (F-bounded) raw type renders as `Recursive[_ <: AnyRef]`
      _ <- assertStub(
        "def impossible@@",
        "impossible",
        "def impossible(iDontEven: Recursive[_ <: AnyRef]): Unit = ${0:???}",
      )
      _ <- assertStub(
        "def bounded@@",
        "bounded",
        "def bounded(usesRaw: Bounded[_ <: Number]): Unit = ${0:???}",
      )
      _ <- assertStub(
        "def box@@",
        "box",
        "def box(b: Box[_]): Unit = ${0:???}",
      )
      _ <- assertStub(
        "def pair@@",
        "pair",
        "def pair(p: Pair[_, _]): Unit = ${0:???}",
      )
      _ <- assertStub(
        "def makeBox@@",
        "makeBox",
        "def makeBox(): Box[_] = ${0:???}",
      )
    } yield ()
  }

  test("java-raw-type-implement-all") {
    cleanWorkspace()
    for {
      _ <- initialize(rawTypeLayout("  // @@"))
      _ <- server.didOpen(naivetyFile)
      // "Implement all members" renders every raw type. (Members after the first
      // are flush-left because the harness applies the edit without
      // auto-indentation.)
      _ <- assertCompletionEdit(
        "def@@",
        """|package example
           |class Naivety extends IllConceived {
           |  def impossible(iDontEven: Recursive[_ <: AnyRef]): Unit = ${0:???}
           |
           |def bounded(usesRaw: Bounded[_ <: Number]): Unit = ${0:???}
           |
           |def box(b: Box[_]): Unit = ${0:???}
           |
           |def pair(p: Pair[_, _]): Unit = ${0:???}
           |
           |def makeBox(): Box[_] = ${0:???}
           |
           |}
           |""".stripMargin,
        filenameOpt = Some(naivetyFile),
        filter = _.contains("Implement"),
      )
    } yield ()
  }

  test("scope") {
    cleanWorkspace()
    for {
      _ <- initialize(
        """/metals.json
          |{
          |  "a": {}
          |}
          |/a/src/main/scala/a/B.scala
          |package b
          |case class Query()
          |
          |/a/src/main/scala/a/A.scala
          |package a
          |
          |object A {
          |}
          |""".stripMargin
      )
      _ <- server.didOpen("a/src/main/scala/a/A.scala")
      _ <- server.didChange("a/src/main/scala/a/A.scala")(_ =>
        """|package a
           |
           |object A {
           |  val k = Qu@@"
           |}
           |""".stripMargin
      )
      _ <- server.didSave("a/src/main/scala/a/A.scala")
      _ <- assertCompletion(
        "  val k = Qu@@",
        """|QuadCurve2D - java.awt.geom
           |QualifiedNameable - javax.lang.model.element
           |Quasiquotes - scala.reflect.api
           |Query - b
           |Query - javax.management
           |QueryEval - javax.management
           |QueryExp - javax.management
           |Queue - java.util
           |Queue - scala.collection.immutable
           |Queue - scala.collection.mutable
           |QueuedJobCount - javax.print.attribute.standard
           |""".stripMargin,
      )
    } yield ()
  }

  test("scope ranking") {
    cleanWorkspace()
    for {
      _ <- initialize(
        """/metals.json
          |{
          |  "a": {}
          |}
          |/a/src/main/scala/a/B.scala
          |package b
          |import scala.concurrent.Future
          |object E {
          | val e = Future.successful("kek")
          |}
          |/a/src/main/scala/a/A.scala
          |package a
          |
          |object A {
          |}
          |""".stripMargin
      )
      _ <- server.didOpen("a/src/main/scala/a/A.scala")
      _ = assertNoDiagnostics()
      _ <- server.didChange("a/src/main/scala/a/A.scala")(_ =>
        """|package a
           |
           |object A {
           |  Fut@@
           |}
           |""".stripMargin
      )
      _ <- server.didSave("a/src/main/scala/a/A.scala")
      _ <- assertCompletion(
        "  Fut@@",
        """
          |Future - scala.concurrent
          |Future - java.util.concurrent
          |FutureOps - scala.jdk.FutureConverters
          |FutureOps - scala.jdk.FutureConverters : [T](f: <?>): scala.jdk.FutureConverters.FutureOps[T] <and> scala.jdk.FutureConverters.FutureOps.type
          |FutureTask - java.util.concurrent
          |RunnableFuture - java.util.concurrent
          |ScheduledFuture - java.util.concurrent
          |FutureConverters - scala.jdk
          |FutureConverters - scala.jdk.javaapi
          |CompletableFuture - java.util.concurrent
          |FutureConvertersImpl - scala.concurrent.impl
          |""".stripMargin,
        saveCompletionOrder = true,
      )
    } yield ()
  }

  test("scope ranking on file change") {
    cleanWorkspace()
    for {
      _ <- initialize(
        """/metals.json
          |{
          |  "a": {}
          |}
          |/a/src/main/scala/a/B.scala
          |package a
          |
          |object E{}
          |
          |/a/src/main/scala/a/A.scala
          |package a
          |
          |object A {
          |}
          |""".stripMargin
      )

      _ <- server.didOpen("a/src/main/scala/a/B.scala")
      _ <- server.didOpen("a/src/main/scala/a/A.scala")
      _ = assertNoDiagnostics()
      _ <- server.didChange("a/src/main/scala/a/A.scala")(_ =>
        """|package a
           |
           |object A {
           |  Fut@@
           |}
           |""".stripMargin
      )
      _ <- server.didSave("a/src/main/scala/a/A.scala")
      _ <- assertCompletion(
        "  Fut@@",
        """
          |Future - java.util.concurrent
          |Future - scala.concurrent
          |FutureOps - scala.jdk.FutureConverters
          |FutureOps - scala.jdk.FutureConverters : [T](f: <?>): scala.jdk.FutureConverters.FutureOps[T] <and> scala.jdk.FutureConverters.FutureOps.type
          |FutureTask - java.util.concurrent
          |RunnableFuture - java.util.concurrent
          |ScheduledFuture - java.util.concurrent
          |FutureConverters - scala.jdk
          |FutureConverters - scala.jdk.javaapi
          |CompletableFuture - java.util.concurrent
          |FutureConvertersImpl - scala.concurrent.impl
          |""".stripMargin,
        saveCompletionOrder = true,
      )
      _ <- server.didChange("a/src/main/scala/a/A.scala")(_ =>
        """|package a
           |
           |object A {
           |}""".stripMargin
      )
      _ <- server.didSave("a/src/main/scala/a/A.scala")

      // add scala Future reference in other file
      _ = assertNoDiagnostics()
      _ <- server.didChange("a/src/main/scala/a/B.scala")(_ =>
        """|package a
           |import scala.concurrent.Future
           |object E {
           | val e = Future.successful("kek")
           |}
           |""".stripMargin
      )
      _ <- server.didSave("a/src/main/scala/a/B.scala")
      _ = assertNoDiagnostics()
      _ <- server.didChange("a/src/main/scala/a/A.scala")(_ =>
        """|package a
           |
           |object A {
           |  Fut@@
           |}
           |""".stripMargin
      )
      _ <- server.didSave("a/src/main/scala/a/A.scala")

      // check that completions changed
      _ <- assertCompletion(
        "  Fut@@",
        """
          |Future - scala.concurrent
          |Future - java.util.concurrent
          |FutureOps - scala.jdk.FutureConverters
          |FutureOps - scala.jdk.FutureConverters : [T](f: <?>): scala.jdk.FutureConverters.FutureOps[T] <and> scala.jdk.FutureConverters.FutureOps.type
          |FutureTask - java.util.concurrent
          |RunnableFuture - java.util.concurrent
          |ScheduledFuture - java.util.concurrent
          |FutureConverters - scala.jdk
          |FutureConverters - scala.jdk.javaapi
          |CompletableFuture - java.util.concurrent
          |FutureConvertersImpl - scala.concurrent.impl
          |""".stripMargin,
        saveCompletionOrder = true,
      )
    } yield ()
  }

  test("package-object") {
    cleanWorkspace()
    for {
      _ <- initialize(
        s"""/metals.json
           |{
           |  "a": { "scalaVersion": "${V.scala213}" }
           |}
           |/a/src/main/scala/a/Main.scala
           |package a
           |object Main extends App {
           |  def foo(n: FancyInt, k: Int): Unit = {
           |    // @@
           |  }
           |}
           |/a/src/main/scala/a/package.scala
           |package object a {
           |  type FancyInt = Int
           |}
           |""".stripMargin
      )
      _ <- server.didOpen("a/src/main/scala/a/Main.scala")
      _ = assertNoDiagnostics()
      _ <- assertCompletion(
        "n.max@@",
        """|max(that: Double): Double
           |max(that: Float): Float
           |max(that: Int): Int
           |max(that: Long): Long
           |""".stripMargin,
        filename = Some("a/src/main/scala/a/Main.scala"),
      )
    } yield ()
  }

  test("zio-type-members") {
    cleanWorkspace()
    for {
      _ <- initialize(
        s"""/metals.json
           |{
           |  "a": { 
           |    "scalaVersion": "${V.scala213}",
           |    "libraryDependencies": ["dev.zio::zio:2.1.20"]
           |  }
           |}
           |/a/src/main/scala/a/Main.scala
           |package a
           |object Main {
           |  // @@
           |}
           |""".stripMargin
      )
      _ <- server.didOpen("a/src/main/scala/a/Main.scala")
      _ = assertNoDiagnostics()
      _ <- assertCompletion(
        "  def test: UIO@@",
        """|UIO - zio.package [+A] = UIO
           |URIO - zio.package [-R, +A] = URIO
           |UncheckedIOException - java.io
           |UnlessZIO - zio.ZIO
           |UnlessZIODiscard - zio.ZIO
           |""".stripMargin,
        filename = Some("a/src/main/scala/a/Main.scala"),
      )
    } yield ()
  }

  test("non-reachable-type-members") {
    cleanWorkspace()
    for {
      _ <- initialize(
        s"""/metals.json
           |{
           |  "a": { 
           |    "scalaVersion": "${V.scala213}",
           |    "libraryDependencies": ["dev.zio::zio:2.1.20"]
           |  },
           |  "b": { 
           |    "scalaVersion": "${V.scala213}"
           |  }
           |}
           |/b/src/main/scala/b/Main.scala
           |package b
           |object Main {
           |  // @@
           |}
           |""".stripMargin
      )
      _ <- server.didOpen("b/src/main/scala/b/Main.scala")
      _ = assertNoDiagnostics()
      _ <- assertCompletion(
        "  def test: UIO@@",
        """|UncheckedIOException - java.io
           |""".stripMargin,
        filename = Some("b/src/main/scala/b/Main.scala"),
      )
    } yield ()
  }

  test("local-type-members") {
    cleanWorkspace()
    for {
      _ <- initialize(
        s"""/metals.json
           |{
           |  "a": { 
           |    "scalaVersion": "${V.scala213}"
           |  }
           |}
           |/a/src/main/scala/a/b/package.scala
           |package object b {
           |  type MyList[A] = List[A]
           |}
           |/a/src/main/scala/a/Main.scala
           |package a
           |object Main {
           |  // @@
           |}
           |""".stripMargin
      )
      _ <- server.didOpen("a/src/main/scala/a/Main.scala")
      _ = assertNoDiagnostics()
      _ <- assertCompletion(
        "  def test: My@@",
        """|MyList - b.package [A] = MyList
           |""".stripMargin,
        filename = Some("a/src/main/scala/a/Main.scala"),
      )
    } yield ()
  }
  // https://github.com/scalameta/metals/issues/8426
  test("java-annotation-private") {
    cleanWorkspace()
    for {
      _ <- initialize(
        """/metals.json
          |{
          |  "a": {}
          |}
          |/a/src/main/java/a/A.java
          |package a;
          |
          |// @@
          |public class A {
          |  String name = "";
          |}
          |/a/src/main/java/test/annon/AnnotationPrivate.java
          |package test.annon;
          |
          |import java.lang.annotation.ElementType;
          |import java.lang.annotation.Target;
          |
          |@Target(ElementType.TYPE)
          |@interface AnnotationPrivate {}
          |/a/src/main/java/test/annon/AnnotationPublic.java
          |package test.annon;
          |
          |import java.lang.annotation.ElementType;
          |import java.lang.annotation.Target;
          |
          |@Target(ElementType.TYPE)
          |public @interface AnnotationPublic {}
          |""".stripMargin
      )
      _ <- server.didSave("a/src/main/java/a/A.java")
      _ <- assertCompletion(
        "@AnnotationP@@",
        """|AnnotationPublic - test.annon
           |""".stripMargin,
        filename = Some("a/src/main/java/a/A.java"),
      )
    } yield ()
  }

  // https://github.com/scalameta/metals/pull/8594
  test("java-constructor-completion") {
    cleanWorkspace()
    for {
      _ <- initialize(
        """/metals.json
          |{
          |  "a": {}
          |}
          |/a/src/main/java/a/Test.java
          |package a;
          |
          |public class Test {
          |  public void f(){
          |    Test t = // @@
          |  }
          |}
          |""".stripMargin
      )
      _ <- server.didSave("a/src/main/java/a/Test.java")
      _ <- assertCompletionItemResolve(
        "new Tes@@",
        expectedLabel = "Test()",
        expectedDoc = Some(""),
        expectedInsertText = Some("Test()"),
        filename = Some("a/src/main/java/a/Test.java"),
      )
    } yield ()
  }

  test("java-completion-import") {
    cleanWorkspace()
    for {
      _ <- initialize(
        """/metals.json
          |{
          |  "a": {}
          |}
          |/a/src/main/java/a/Test.java
          |package a;
          |
          |public class Test {
          |  // @@
          |}
          |/a/src/main/java/a/Foo.java
          |package a;
          |
          |public class Foo {
          |}
          |""".stripMargin
      )
      _ <- server.didSave("a/src/main/java/a/Test.java")
      _ <- assertCompletionItemResolve(
        "Foo@@",
        expectedLabel = "Foo - a",
        expectedDoc = Some(""),
        expectedInsertText = Some("Foo"),
        filename = Some("a/src/main/java/a/Test.java"),
      )
    } yield ()
  }

  test("java-completion-import2") {
    cleanWorkspace()
    for {
      _ <- initialize(
        """/metals.json
          |{
          |  "a": {}
          |}
          |/a/src/main/java/a/Test.java
          |package
          |a;
          |
          |public class Test {
          |  // @@
          |}
          |/a/src/main/java/b/Foo.java
          |package b;
          |
          |public class Foo {
          |}
          |""".stripMargin
      )
      _ <- server.didSave("a/src/main/java/a/Test.java")
      _ <- assertCompletionItemResolve(
        "Foo@@",
        expectedLabel = "Foo - b",
        expectedDoc = Some(""),
        expectedInsertText = Some("Foo"),
        additionalStartLines = List(1),
        additionalInsertTexts = List(
          """
            |
            |import b.Foo;""".stripMargin
        ),
        filename = Some("a/src/main/java/a/Test.java"),
      )
    } yield ()
  }
}
