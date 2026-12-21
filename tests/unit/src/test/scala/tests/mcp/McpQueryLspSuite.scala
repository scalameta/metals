package tests.mcp

import java.nio.file.Path

import scala.meta.internal.metals.BuildInfo as V
import scala.meta.internal.metals.WorkspaceSymbolInformation
import scala.meta.internal.metals.mcp.McpPrinter.*
import scala.meta.internal.metals.mcp.SymbolType
import scala.meta.internal.semanticdb.SymbolInformation.Kind

import ch.epfl.scala.bsp4j.BuildTargetIdentifier
import org.eclipse.lsp4j.Range
import tests.BaseLspSuite

class McpQueryLspSuite extends BaseLspSuite("query") {

  // @kasiaMarek: missing:
  // - methods / values from dependencies (to think about)
  // - type aliases from dependencies
  test("glob search all types - workspace") {
    cleanWorkspace()
    for {
      _ <- initialize(
        s"""
           |/metals.json
           |{"a": {}}
           |/a/src/main/scala/com/test/TestClass.scala
           |package com.test
           |
           |class TestClass {
           |  def testMethod(param: String): String = param
           |  val testValue: Int = 42
           |}
           |
           |case class TestCaseClass()
           |
           |object TestObject {
           |  def apply(): TestClass = new TestClass()
           |  def testFunction(x: Int): Int = x * 2
           |}
           |
           |trait TestTrait {
           |  def abstractMethod(x: Double): Double
           |}
           |
           |/a/src/main/scala/com/test/matching/MatchingUtil.scala
           |package com.test.matching
           |
           |object MatchingUtil {
           |  def matchPattern(input: String, pattern: String): Boolean = {
           |    input.matches(pattern)
           |  }
           |}
           |
           |/a/src/main/scala/com/test/NonMatching.scala
           |package com.test
           |
           |// This class should NOT match "test" queries but should match "matching" queries
           |class NonMatchingClass {
           |  def someMethod(): Unit = ()
           |  val someValue: Int = 100
           |}
           |
           |// This object should NOT match "test" queries or "matching" queries
           |object HelperObject {
           |  def helperFunction(): Unit = ()
           |}
           |
           |/a/src/main/scala/com/other/OtherPackage.scala
           |package com.other
           |
           |// This should NOT match "matching" queries or "test" queries
           |object OtherUtil {
           |  def otherPattern(): Boolean = true
           |}
           |""".stripMargin
      )
      _ <- server.didOpen("a/src/main/scala/com/test/TestClass.scala")
      _ = assertNoDiagnostics()
      // Test searching for "test" - should find packages, classes, objects, trait
      result <- server.headServer.mcpQueryEngine.globSearch(
        "test",
        Set.empty,
      )
      _ = assertNoDiff(
        result.show,
        """|class com.test.TestCaseClass
           |class com.test.TestClass
           |class java.awt.dnd.SerializationTester
           |method com.test.TestClass.testMethod
           |method com.test.TestClass.testValue
           |method com.test.TestObject.testFunction
           |object com.test.TestObject
           |package com.test
           |trait com.test.TestTrait
           |""".stripMargin,
        "query: globSearch(\"test\", Set.empty)",
      )

      // Test searching for "matching" - should find package and object
      matching <- server.headServer.mcpQueryEngine.globSearch(
        "matching",
        Set.empty,
      )
      _ = assertNoDiff(
        matching.show,
        """|class com.test.NonMatchingClass
           |object com.test.matching.MatchingUtil
           |package com.test.matching
           |""".stripMargin,
        "query: globSearch(\"matching\", Set.empty)",
      )

      testClasses <- server.headServer.mcpQueryEngine.globSearch(
        "test",
        Set(SymbolType.Class),
      )
      // Test searching for "test" with class filter
      _ = assertNoDiff(
        testClasses.show,
        """|class com.test.TestCaseClass
           |class com.test.TestClass
           |class java.awt.dnd.SerializationTester
           |""".stripMargin,
        "query: globSearch(\"test\", Set(SymbolType.Class))",
      )

      methods <- server.headServer.mcpQueryEngine
        .globSearch(
          "method",
          Set(SymbolType.Method, SymbolType.Function),
        )
      // Test searching for methods
      _ = assertNoDiff(
        methods.show,
        """|method com.test.NonMatchingClass.someMethod
           |method com.test.TestClass.testMethod
           |method com.test.TestTrait.abstractMethod
           |""".stripMargin,
        "query: globSearch(\"method\", Set(SymbolType.Method, SymbolType.Function))",
      )
    } yield ()
  }

  test("glob search case insensitive - workspace") {
    cleanWorkspace()
    for {
      _ <- initialize(
        s"""
           |/metals.json
           |{"a": {}}
           |/a/src/main/scala/com/test/CaseSensitivity.scala
           |package com.test
           |
           |class CamelCaseClass {
           |  def camelCaseMethod(): Unit = ()
           |}
           |
           |object UPPERCASE_OBJECT {
           |  def UPPERCASE_METHOD = 100
           |}
           |
           |object lowercase_object {
           |  def lowercase_method(): Unit = ()
           |}
           |
           |// Adversary samples that should NOT match specific queries
           |class ComelPrefix { // typo
           |  // Shouldn't match any query
           |}
           |
           |object SUPERCASE {
           |  // Shouldn't match any query
           |}
           |
           |class FuNnyCaSe {
           |  // Shouldn't match any query
           |}
           |""".stripMargin
      )
      _ <- server.didOpen("a/src/main/scala/com/test/CaseSensitivity.scala")
      _ = assertNoDiagnostics()

      // Case insensitive search for "camel"
      camel <- server.headServer.mcpQueryEngine.globSearch(
        "camel",
        Set.empty,
      )
      _ = assertNoDiff(
        camel.show,
        """|class com.test.CamelCaseClass
           |method com.test.CamelCaseClass.camelCaseMethod
           |""".stripMargin,
      )

      uppercase <- server.headServer.mcpQueryEngine.globSearch(
        "uppercase",
        Set.empty,
      )
      // Case insensitive search for "UPPERCASE"
      _ = assertNoDiff(
        uppercase.show,
        """|class javax.swing.text.MaskFormatter.UpperCaseCharacter
           |constructor javax.swing.text.MaskFormatter.UpperCaseCharacter.
           |method com.test.UPPERCASE_OBJECT.UPPERCASE_METHOD
           |object com.test.UPPERCASE_OBJECT
           |""".stripMargin,
      )

      lowercase <- server.headServer.mcpQueryEngine.globSearch(
        "lowercase",
        Set.empty,
      )
      // Case insensitive search for "lowercase"
      _ = assertNoDiff(
        lowercase.show,
        """|class javax.swing.text.MaskFormatter.LowerCaseCharacter
           |constructor javax.swing.text.MaskFormatter.LowerCaseCharacter.
           |method com.test.lowercase_object.lowercase_method
           |object com.test.lowercase_object
           |""".stripMargin,
      )
    } yield ()
  }

  test("glob search packages - workspace") {
    cleanWorkspace()
    for {
      _ <- initialize(
        s"""
           |/metals.json
           |{"a": {}}
           |/a/src/main/scala/com/test/nested/package1/Class1.scala
           |package com.test.nested.package1
           |
           |class Class1
           |
           |/a/src/main/scala/com/test/nested/package2/Class2.scala
           |package com.test.nested.package2
           |
           |class Class2
           |
           |/a/src/main/scala/com/example/ExampleClass.scala
           |package com.example
           |
           |class ExampleClass
           |
           |/a/src/main/scala/com/test/pkgtools/NotAPackage.scala
           |package com.test.pkgtools
           |
           |// Should NOT match "package" query
           |class NotAPackage
           |
           |/a/src/main/scala/org/test/DistantTest.scala
           |package org.test
           |
           |// Should NOT match "com.test" query
           |class DistantTest
           |
           |/a/src/main/scala/com/test/elements/NotNested.scala
           |package com.test.elements
           |
           |// Should NOT match "nested" query
           |class NotNested
           |""".stripMargin
      )
      _ <- server.didOpen(
        "a/src/main/scala/com/test/nested/package1/Class1.scala"
      )
      _ = assertNoDiagnostics()

      // Search for all packages
      packages <- server.headServer.mcpQueryEngine
        .globSearch(
          "package",
          Set(SymbolType.Package),
        )
      _ = assertNoDiff(
        packages.show,
        """|package com.test.nested.package1
           |package com.test.nested.package2
           |""".stripMargin,
      )

      // Search for test packages
      testPackages <- server.headServer.mcpQueryEngine
        .globSearch(
          "test",
          Set(SymbolType.Package),
        )
      _ = assertNoDiff(
        testPackages.show,
        """|package com.test
           |package org.test
           |""".stripMargin,
      )

      // Search for nested packages
      nestedPackages <- server.headServer.mcpQueryEngine
        .globSearch(
          "nested",
          Set(SymbolType.Package),
        )
      _ = assertNoDiff(
        nestedPackages.show,
        """|package com.test.nested
           |""".stripMargin,
      )
    } yield ()
  }

  test("glob search mid-word - workspace") {
    cleanWorkspace()
    for {
      _ <- initialize(
        s"""
           |/metals.json
           |{"a": {}}
           |/a/src/main/scala/com/test/MidWordProbe.scala
           |package com.test
           |
           |class MidWordProbe
           |""".stripMargin
      )
      _ <- server.didOpen("a/src/main/scala/com/test/MidWordProbe.scala")
      _ = assertNoDiagnostics()

      prefixMatch <- server.headServer.mcpQueryEngine.globSearch(
        "MidWord",
        Set(SymbolType.Class),
      )
      _ = assertNoDiff(
        prefixMatch.show,
        """|class com.test.MidWordProbe
           |""".stripMargin,
        "query: globSearch(\"MidWord\", Set(SymbolType.Class))",
      )

      // `McpSymbolSearch.matches` accepts this substring, but the candidate
      // lookup in `WorkspaceSymbolQuery.matches` rejects it. This asserts a
      // deficiency: if candidate lookup ever matches substrings, invert the
      // assertion instead of deleting it.
      midWord <- server.headServer.mcpQueryEngine.globSearch(
        "idWordProbe",
        Set(SymbolType.Class),
      )
      _ = assert(
        !midWord.show.contains("MidWordProbe"),
        s"""|query: globSearch("idWordProbe", Set(SymbolType.Class))
            |expected no `MidWordProbe` result, but got:
            |${midWord.show}""".stripMargin,
      )
    } yield ()
  }

  test("glob search all modules - workspace") {
    cleanWorkspace()
    for {
      // modules without a dependency between them, so that neither module's
      // transitive sources cover the other one
      _ <- initialize(
        s"""
           |/metals.json
           |{"a": {}, "b": {}}
           |/a/src/main/scala/com/mcpshared/McpProbeAlpha.scala
           |package com.mcpshared
           |
           |class McpProbeAlpha
           |/b/src/main/scala/com/mcpshared/McpProbeBeta.scala
           |package com.mcpshared
           |
           |class McpProbeBeta
           |""".stripMargin
      )
      _ <- server.didOpen("a/src/main/scala/com/mcpshared/McpProbeAlpha.scala")
      _ = assertNoDiagnostics()

      // symbols from every module are returned, without a file in focus
      classes <- server.headServer.mcpQueryEngine.globSearch(
        "McpProbe",
        Set(SymbolType.Class),
      )
      _ = assertNoDiff(
        classes.show,
        """|class com.mcpshared.McpProbeAlpha
           |class com.mcpshared.McpProbeBeta
           |""".stripMargin,
        "query: globSearch(\"McpProbe\", Set(SymbolType.Class))",
      )
      _ = assertEquals(classes.cappedByResultLimit, false)
      _ = assertEquals(classes.searchBudgetExhausted, false)

      // the package is declared in both modules, but reported once
      packages <- server.headServer.mcpQueryEngine.globSearch(
        "mcpshared",
        Set(SymbolType.Package),
      )
      _ = assertNoDiff(
        packages.show,
        """|package com.mcpshared
           |""".stripMargin,
        "query: globSearch(\"mcpshared\", Set(SymbolType.Package))",
      )

      // packages are not returned when the requested types exclude them
      notPackages <- server.headServer.mcpQueryEngine.globSearch(
        "mcpshared",
        Set(SymbolType.Class),
      )
      _ = assertNoDiff(
        notPackages.show,
        "No symbols found.",
        "query: globSearch(\"mcpshared\", Set(SymbolType.Class))",
      )
    } yield ()
  }

  test("glob search ignores packages from unknown targets") {
    cleanWorkspace()
    for {
      _ <- initialize(
        s"""
           |/metals.json
           |{"a": {}}
           |/a/src/main/scala/com/active/Main.scala
           |package com.active
           |
           |object Main
           |""".stripMargin
      )
      _ <- server.didOpen("a/src/main/scala/com/active/Main.scala")
      _ = assertNoDiagnostics()

      // Package entries can outlive their build targets after a build reimport.
      _ = server.headServer.workspaceSymbols.addWorkspacePackages(
        Seq(
          WorkspaceSymbolInformation(
            "com/staleprobe/StaleProbe#",
            Kind.CLASS,
            new Range(),
          )
        ),
        new BuildTargetIdentifier("stale-target"),
      )
      result <- server.headServer.mcpQueryEngine.globSearch(
        "staleprobe",
        Set(SymbolType.Package),
      )
      _ = assertNoDiff(
        result.show,
        "No symbols found.",
        "packages from build targets that no longer exist must be ignored",
      )
    } yield ()
  }

  test("glob search module dependency - workspace") {
    cleanWorkspace()
    for {
      _ <- initialize(
        s"""
           |/metals.json
           |{
           |  "a": {},
           |  "b": {"libraryDependencies": ["com.lihaoyi::sourcecode:0.1.7"]}
           |}
           |/a/src/main/scala/com/module_a/OnlyA.scala
           |package com.module_a
           |
           |class OnlyA
           |/b/src/main/scala/com/module_b/OnlyB.scala
           |package com.module_b
           |
           |class OnlyB
           |""".stripMargin
      )
      _ <- server.didOpen("a/src/main/scala/com/module_a/OnlyA.scala")
      _ = assertNoDiagnostics()

      // `sourcecode` is only on module "b"'s classpath, dependency search is
      // workspace wide regardless
      result <- server.headServer.mcpQueryEngine.globSearch(
        "Enclosing",
        Set(SymbolType.Class, SymbolType.Object),
      )
      _ = assert(
        result.show.contains("sourcecode.Enclosing"),
        s"""|query: globSearch("Enclosing", Set(SymbolType.Class, SymbolType.Object))
            |expected a `sourcecode.Enclosing` result, but got:
            |${result.show}""".stripMargin,
      )
    } yield ()
  }

  test("glob search budget exhausted - dependencies") {
    cleanWorkspace()
    for {
      _ <- initialize(
        s"""
           |/metals.json
           |{"a": {}}
           |/a/src/main/scala/Main.scala
           |object Main
           |""".stripMargin
      )
      _ <- server.didOpen("a/src/main/scala/Main.scala")
      _ = assertNoDiagnostics()

      // longer than `Fuzzy.PrefixSearchLimit`, so not a short query, but broad
      // enough to exceed `ClasspathSearch.maxNonExactMatches`, which allows 10
      // non-exact matches, all of them from the JDK here
      result <- server.headServer.mcpQueryEngine.globSearch(
        "String",
        Set.empty,
      )
      _ = assert(
        result.searchBudgetExhausted,
        s"""|query: globSearch("String", Set.empty)
            |expected the classpath search to report incompleteness, but got:
            |${result.show}""".stripMargin,
      )
      _ = assertEquals(result.cappedByResultLimit, false)
      _ = assertEquals(
        result.show.linesIterator.toList.lastOption,
        Some(
          "[The search stopped early, matches may exist beyond it. " +
            "Use a longer or more specific query.]"
        ),
        s"""|query: globSearch("String", Set.empty)
            |expected an incompleteness notice, but got:
            |${result.show}""".stripMargin,
      )
    } yield ()
  }

  test("inspect") {
    cleanWorkspace()
    for {
      _ <- initialize(
        s"""
           |/metals.json
           |{"a": {}}
           |/a/src/main/scala/com/test/nested/package1/Class1.scala
           |package com.test.nested.package1
           |
           |class Class1(m: Int) {
           |  def add(x: Int, y: Int): Int = x + y
           |  def add(x: Int): Int = x + m
           |  def substract(x: Int, y: Int): Int = x - y
           |}
           |
           |object Class1 {
           |  def someFunction(x: Int): Int = x * 2
           |}
           |
           |trait Trait1
           |
           |/a/src/main/scala/com/test/nested/package2/Class2.scala
           |package com.test.nested.package2
           |
           |class Class2
           |
           |/a/src/main/scala/com/test/nested/package1/deeper/Class2.scala
           |package com.test.nested.package1.deeper
           |
           |object O
           |/a/src/main/scala/com/test/nested/package2/Nested.scala
           |package com.test.nested.package2
           |
           |class Bar {
           |  object Foo {
           |    class Nested {
           |      def someMethod: Int = 42
           |    }
           |  }
           |}
           |""".stripMargin
      )
      _ <- server.didOpen(
        "a/src/main/scala/com/test/nested/package2/Class2.scala"
      )
      _ = assertNoDiagnostics()
      path = server.toPath(
        "a/src/main/scala/com/test/nested/package2/Class2.scala"
      )
      res <- server.headServer.mcpQueryEngine.inspect(
        "com.test.nested.package1.Class1",
        path,
      )
      _ = assertNoDiff(
        res.show,
        """|class Class1
           |	 - <init>(m: Int): Class1
           |	 - add(x: Int): Int
           |	 - add(x: Int, y: Int): Int
           |	 - substract(x: Int, y: Int): Int
           |object Class1
           |	 - someFunction(x: Int): Int
           |""".stripMargin,
      )
      resPkg <- server.headServer.mcpQueryEngine.inspect(
        "com.test.nested.package1",
        path,
      )
      _ = assertNoDiff(
        resPkg.show,
        """|package com.test.nested.package1
           |	 - Class1 com.test.nested.package1
           |	 - Trait1
           |	 - deeper
           |""".stripMargin,
      )
      resMethod <- server.headServer.mcpQueryEngine.inspect(
        "com.test.nested.package1.Class1.add",
        path,
      )
      _ = assertNoDiff(
        resMethod.show,
        """|method add(x: Int): Int
           |method add(x: Int, y: Int): Int
           |""".stripMargin,
      )
      resNested <- server.headServer.mcpQueryEngine.inspect(
        "com.test.nested.package2.Bar.Foo.Nested",
        path,
      )
      _ = assertNoDiff(
        resNested.show,
        """|class Nested
           |	 - <init>(): mcp0.Foo.Nested
           |	 - someMethod: Int
           |	Given synthetic values for path-dependent types:
           |	 - mcp0: com.test.nested.package2.Bar
           |""".stripMargin,
      )
    } yield ()
  }

  test("inspect-scala3") {
    cleanWorkspace()
    for {
      _ <- initialize(
        s"""
           |/metals.json
           |{"a": {"scalaVersion": "${V.scala3}"}}
           |/a/src/main/scala/com/test/Class1.scala
           |package com.test
           |
           |class Class1(m: Int) {
           |  def add(x: Int): Int = x + m
           |}
           |
           |object Class1 {
           |  def someFunction(x: Int): Int = x * 2
           |}
           |""".stripMargin
      )
      _ <- server.didOpen("a/src/main/scala/com/test/Class1.scala")
      _ = assertNoDiagnostics()
      res <- server.headServer.mcpQueryEngine.inspect(
        "com.test.Class1",
        server.toPath("a/src/main/scala/com/test/Class1.scala"),
      )
      _ = assertNoDiff(
        res.show,
        """|class Class1
           |	 - Class1(m: Int)
           |	 - add(x: Int): Int
           |object Class1
           |	 - someFunction(x: Int): Int
           |	 - apply(m: Int): Class1
           |""".stripMargin,
      )
      resPredef <- server.headServer.mcpQueryEngine.inspect(
        "scala.Predef",
        server.toPath("a/src/main/scala/com/test/Class1.scala"),
      )
      _ = assert(clue(resPredef.show).contains(" - println(x: Any): Unit"))
    } yield ()
  }

  def checkInspectCaseClass(
      name: String,
      scalaVersion: String,
      expected: String,
  ): Unit =
    test(name) {
      cleanWorkspace()
      for {
        _ <- initialize(
          s"""
             |/metals.json
             |{"a": {"scalaVersion": "$scalaVersion"}}
             |/a/src/main/scala/com/test/Point.scala
             |package com.test
             |
             |case class Point(x: Int)
             |""".stripMargin
        )
        _ <- server.didOpen("a/src/main/scala/com/test/Point.scala")
        _ = assertNoDiagnostics()
        res <- server.headServer.mcpQueryEngine.inspect(
          "com.test.Point",
          server.toPath("a/src/main/scala/com/test/Point.scala"),
        )
        _ = assertNoDiff(res.show, expected)
      } yield ()
    }

  checkInspectCaseClass(
    "inspect-case-class-scala2",
    V.scala213,
    """|class Point
       |	 - <init>(x: Int): Point
       |	 - x: Int
       |	 - canEqual(x$1: Any): Boolean
       |	 - copy(x: Int = ...): Point
       |	 - productArity: Int
       |	 - productElement(x$1: Int): Any
       |	 - productElementName(x$1: Int): String
       |	 - productIterator: Iterator[Any]
       |	 - productPrefix: String
       |	 - productElementNames: Iterator[String]
       |""".stripMargin,
  )

  checkInspectCaseClass(
    "inspect-case-class-scala3",
    V.scala3,
    """|class Point
       |	 - Point(x: Int)
       |	 - x: Int
       |	 - _1: Int
       |	 - canEqual(that: Any): Boolean
       |	 - copy(x: Int = ...): Point
       |	 - productArity: Int
       |	 - productElement(n: Int): Any
       |	 - productElementName(n: Int): String
       |	 - productPrefix: String
       |	 - productElementNames: Iterator[String]
       |	 - productIterator: Iterator[Any]
       |""".stripMargin,
  )

  test("inspect-universal-overloads") {
    cleanWorkspace()
    for {
      _ <- initialize(
        s"""
           |/metals.json
           |{"a": {}}
           |/a/src/main/scala/com/test/Point.scala
           |package com.test
           |
           |class Point(x: Int) {
           |  override def toString: String = s"Point($$x)"
           |  def toString(radix: Int): String = Integer.toString(x, radix)
           |  override def hashCode(): Int = x
           |  override def equals(other: Any): Boolean = false
           |  def equals(other: Point, strict: Boolean): Boolean = strict
           |}
           |""".stripMargin
      )
      _ <- server.didOpen("a/src/main/scala/com/test/Point.scala")
      _ = assertNoDiagnostics()
      res <- server.headServer.mcpQueryEngine.inspect(
        "com.test.Point",
        server.toPath("a/src/main/scala/com/test/Point.scala"),
      )
      _ = assertNoDiff(
        res.show,
        """|class Point
           |	 - <init>(x: Int): Point
           |	 - equals(other: Point, strict: Boolean): Boolean
           |	 - toString(radix: Int): String
           |""".stripMargin,
      )
    } yield ()
  }

  def checkInspectWorkspaceExtensions(
      name: String,
      scalaVersion: String,
      syntax: String,
      expected: String,
  ): Unit =
    test(name) {
      cleanWorkspace()
      for {
        _ <- initialize(
          s"""
             |/metals.json
             |{"a": {"scalaVersion": "$scalaVersion"}}
             |/a/src/main/scala/com/test/Point.scala
             |package com.test
             |
             |class Point(val x: Int)
             |/a/src/main/scala/com/test/syntax/package.scala
             |$syntax
             |""".stripMargin
        )
        _ <- server.didOpen("a/src/main/scala/com/test/Point.scala")
        _ <- server.didOpen("a/src/main/scala/com/test/syntax/package.scala")
        _ = assertNoDiagnostics()
        res <- server.headServer.mcpQueryEngine.inspect(
          "com.test.Point",
          server.toPath("a/src/main/scala/com/test/Point.scala"),
        )
        _ = assertNoDiff(res.show, expected)
      } yield ()
    }

  checkInspectWorkspaceExtensions(
    "inspect-workspace-implicit-class",
    V.scala213,
    """|package com.test
       |
       |package object syntax {
       |  implicit class AnyOps[A](a: A) {
       |    def ===(other: A): Boolean = a == other
       |  }
       |  implicit class PointOps(point: com.test.Point) {
       |    def ~(other: com.test.Point): Int = point.x + other.x
       |  }
       |}
       |""".stripMargin,
    """|class Point
       |	 - <init>(x: Int): Point
       |	 - x: Int
       |""".stripMargin,
  )

  checkInspectWorkspaceExtensions(
    "inspect-workspace-extension-scala3",
    V.scala3,
    """|package com.test.syntax
       |
       |extension [A](a: A) def ===(other: A): Boolean = a == other
       |
       |implicit class PointOps(point: com.test.Point) {
       |  def ~(other: com.test.Point): Int = point.x + other.x
       |}
       |""".stripMargin,
    """|class Point
       |	 - Point(x: Int)
       |	 - x: Int
       |""".stripMargin,
  )

  def checkInspectCompanionExtensions(
      name: String,
      scalaVersion: String,
      companion: String,
      expected: String,
  ): Unit =
    test(name) {
      cleanWorkspace()
      for {
        _ <- initialize(
          s"""
             |/metals.json
             |{"a": {"scalaVersion": "$scalaVersion"}}
             |/a/src/main/scala/com/test/Point.scala
             |package com.test
             |
             |class Point(val x: Int)
             |
             |$companion
             |""".stripMargin
        )
        _ <- server.didOpen("a/src/main/scala/com/test/Point.scala")
        _ = assertNoDiagnostics()
        res <- server.headServer.mcpQueryEngine.inspect(
          "com.test.Point",
          server.toPath("a/src/main/scala/com/test/Point.scala"),
        )
        _ = assertNoDiff(res.show, expected)
      } yield ()
    }

  checkInspectCompanionExtensions(
    "inspect-companion-implicit-class",
    V.scala213,
    """|object Point {
       |  implicit class PointOps(point: Point) {
       |    def ~(other: Point): Int = point.x + other.x
       |  }
       |}
       |""".stripMargin,
    """|class Point
       |	 - <init>(x: Int): Point
       |	 - x: Int
       |	 - ~(other: Point): Int
       |object Point
       |	 - PointOps
       |	 - PointOps(point: Point): Point.PointOps
       |""".stripMargin,
  )

  checkInspectCompanionExtensions(
    "inspect-companion-extension-scala3",
    V.scala3,
    """|object Point {
       |  extension (point: Point) def ~(other: Point): Int = point.x + other.x
       |}
       |""".stripMargin,
    """|class Point
       |	 - Point(x: Int)
       |	 - x: Int
       |	 - ~(other: Point): Int
       |object Point
       |	 - apply(x: Int): Point
       |	 - ~(other: Point): Int
       |""".stripMargin,
  )

  test("inspect-package-object") {
    cleanWorkspace()
    for {
      _ <- initialize(
        s"""
           |/metals.json
           |{"a": {}}
           |/a/src/main/scala/Main.scala
           |package foo
           |
           |package object o {
           |  def someFunction(x: Int): Int = x * 2
           |}
           |/a/src/main/scala/Bar.scala
           |package foo.o
           |
           |object Bar {
           |  def barFunction(x: Int): Int = x * 3
           |}
           |""".stripMargin
      )
      _ <- server.didOpen(
        "a/src/main/scala/Main.scala"
      )
      resPkgObject <- server.headServer.mcpQueryEngine.inspect(
        "foo.o",
        server.toPath("a/src/main/scala/Main.scala"),
      )
      _ = assertNoDiff(
        resPkgObject.show,
        """|package foo.o
           |	 - Bar foo.o
           |	 - someFunction(x: Int): Int
           |""".stripMargin,
      )
    } yield ()
  }

  test("inspect-java-generic-type (Issue #7932)") {
    cleanWorkspace()
    for {
      _ <- initialize(
        s"""
           |/metals.json
           |{"a": {}}
           |/a/src/main/scala/Main.scala
           |object Main
           |""".stripMargin
      )
      _ <- server.didOpen("a/src/main/scala/Main.scala")
      path = server.toPath("a/src/main/scala/Main.scala")
      result <- server.headServer.mcpQueryEngine.inspect(
        "java.util.function.Consumer",
        path,
      )
      _ = assertNoDiff(
        result.show,
        """|trait Consumer
           |	 - accept(x$1: _$1): Unit
           |	 - andThen(x$1: Consumer[_ >: _$1 <: Object]): Consumer[_$1]
           |""".stripMargin,
      )
    } yield ()
  }

  test("docstrings") {
    cleanWorkspace()
    for {
      _ <- initialize(
        s"""
           |/metals.json
           |{"a": {}}
           |/a/src/main/scala/com/test/nested/package1/Class1.scala
           |package com.test.nested.package1
           |
           |class Class1(m: Int) {
           |  /**
           |  * Adds two integers
           |  * @param x first argument
           |  * @param y second argument
           |  * @return sum of x and y
           |  */
           |  def add(x: Int, y: Int): Int = x + y
           |}
           |""".stripMargin
      )
      _ <- server.didOpen(
        "a/src/main/scala/com/test/nested/package1/Class1.scala"
      )
      _ = assertNoDiagnostics()
      res = server.headServer.mcpQueryEngine.getDocumentation(
        "com.test.nested.package1.Class1.add"
      )

      _ = assertNoDiff(
        res.map(_.show).getOrElse(""),
        """|Adds two integers
           |
           |@param x: first argument
           |@param y: second argument
           |
           |@returns sum of x and y
           |""".stripMargin,
      )
    } yield ()
  }

  test("usages") {
    cleanWorkspace()
    for {
      _ <- initialize(
        s"""
           |/metals.json
           |{"a": {}}
           |/a/src/main/scala/com/test/Class1.scala
           |package com.test
           |
           |class Class1(m: Int) {
           |  def add(x: Int, y: Int): Int = x + y
           |  def superAdd(x: Int, y: Int): Int = add(x, y) + m
           |}
           |/a/src/main/scala/com/test/Class2.scala
           |package com.test
           |
           |object Class2 {
           |  def foo = new Class1(1).add(2, 3)
           |}
           |""".stripMargin
      )
      _ <- server.server.indexingPromise.future
      _ <- server.didOpen(
        "a/src/main/scala/com/test/Class2.scala"
      )
      path = server.toPath(
        "a/src/main/scala/com/test/Class2.scala"
      )
      _ = assertNoDiff(
        server.headServer.mcpQueryEngine
          .getUsages("com.test.Class1.add", path)
          .show(server.workspace),
        s"""|${Path.of("a/src/main/scala/com/test/Class1.scala")}:4
            |${Path.of("a/src/main/scala/com/test/Class1.scala")}:5
            |${Path.of("a/src/main/scala/com/test/Class2.scala")}:4
            |""".stripMargin,
      )
    } yield ()
  }

  test("usages-empty-package") {
    cleanWorkspace()
    for {
      _ <- initialize(
        s"""
           |/metals.json
           |{"a": {}}
           |/a/src/main/scala/EmptyPackageClass.scala
           |class EmptyPackageClass(m: Int) {
           |  def add(x: Int, y: Int): Int = x + y
           |  def superAdd(x: Int, y: Int): Int = add(x, y) + m
           |}
           |
           |/a/src/main/scala/EmptyPackageUsage.scala
           |object EmptyPackageUsage {
           |  def foo = new EmptyPackageClass(1).add(2, 3)
           |}
           |""".stripMargin
      )
      _ <- server.server.indexingPromise.future
      _ <- server.didOpen(
        "a/src/main/scala/EmptyPackageUsage.scala"
      )
      _ = assertNoDiagnostics()
      path = server.toPath(
        "a/src/main/scala/EmptyPackageUsage.scala"
      )
      _ = assertNoDiff(
        server.headServer.mcpQueryEngine
          .getUsages(
            "EmptyPackageClass.add",
            path,
          )
          .show(server.workspace),
        s"""|${Path.of("a/src/main/scala/EmptyPackageClass.scala")}:2
            |${Path.of("a/src/main/scala/EmptyPackageClass.scala")}:3
            |${Path.of("a/src/main/scala/EmptyPackageUsage.scala")}:2
            |""".stripMargin,
      )
    } yield ()
  }

  // Smart fallback tests - no path provided, should auto-detect build target
  test("inspect-smart-fallback") {
    cleanWorkspace()
    for {
      _ <- initialize(
        s"""
           |/metals.json
           |{"a": {}}
           |/a/src/main/scala/com/test/MyClass.scala
           |package com.test
           |
           |class MyClass {
           |  def myMethod(x: Int): Int = x * 2
           |}
           |
           |object MyClass {
           |  def apply(): MyClass = new MyClass()
           |}
           |""".stripMargin
      )
      _ <- server.didOpen("a/src/main/scala/com/test/MyClass.scala")
      _ = assertNoDiagnostics()
      // Call inspect without path - should use smart fallback
      res <- server.headServer.mcpQueryEngine.inspect(
        "com.test.MyClass",
        path = None,
        module = None,
        searchAllTargets = false,
      )
      _ = assertNoDiff(
        res.results.map(_.show).mkString("\n"),
        """|class MyClass
           |	 - <init>(): MyClass
           |	 - myMethod(x: Int): Int
           |object MyClass
           |	 - apply(): MyClass
           |""".stripMargin,
      )
      // Verify primary target is detected
      _ = assert(
        res.primaryTarget.isDefined,
        "Primary target should be detected via smart fallback",
      )
    } yield ()
  }

  test("docstrings-smart-fallback") {
    cleanWorkspace()
    for {
      _ <- initialize(
        s"""
           |/metals.json
           |{"a": {}}
           |/a/src/main/scala/com/test/DocClass.scala
           |package com.test
           |
           |class DocClass {
           |  /**
           |   * Multiplies the input by two.
           |   * @param x the input value
           |   * @return x multiplied by 2
           |   */
           |  def double(x: Int): Int = x * 2
           |}
           |""".stripMargin
      )
      _ <- server.didOpen("a/src/main/scala/com/test/DocClass.scala")
      _ = assertNoDiagnostics()
      // Call getDocumentation without path - should use smart fallback
      res = server.headServer.mcpQueryEngine.getDocumentation(
        "com.test.DocClass.double",
        path = None,
        module = None,
      )
      _ = assertNoDiff(
        res.map(_.show).getOrElse(""),
        """|Multiplies the input by two.
           |
           |@param x: the input value
           |
           |@returns x multiplied by 2
           |""".stripMargin,
      )
    } yield ()
  }

  test("usages-smart-fallback") {
    cleanWorkspace()
    for {
      _ <- initialize(
        s"""
           |/metals.json
           |{"a": {}}
           |/a/src/main/scala/com/test/UsageClass.scala
           |package com.test
           |
           |class UsageClass {
           |  def helper(x: Int): Int = x + 1
           |  def useHelper(x: Int): Int = helper(x) + 1
           |}
           |
           |/a/src/main/scala/com/test/UsageConsumer.scala
           |package com.test
           |
           |object UsageConsumer {
           |  def foo = new UsageClass().helper(5)
           |}
           |""".stripMargin
      )
      _ <- server.server.indexingPromise.future
      _ <- server.didOpen("a/src/main/scala/com/test/UsageClass.scala")
      _ = assertNoDiagnostics()
      // Call getUsages without path - should use smart fallback
      _ = assertNoDiff(
        server.headServer.mcpQueryEngine
          .getUsages(
            "com.test.UsageClass.helper",
            path = None,
            module = None,
          )
          .show(server.workspace),
        s"""|${Path.of("a/src/main/scala/com/test/UsageClass.scala")}:4
            |${Path.of("a/src/main/scala/com/test/UsageClass.scala")}:5
            |${Path.of("a/src/main/scala/com/test/UsageConsumer.scala")}:4
            |""".stripMargin,
      )
    } yield ()
  }

  // Test explicit module parameter
  test("inspect-with-module") {
    cleanWorkspace()
    for {
      _ <- initialize(
        s"""
           |/metals.json
           |{"a": {}}
           |/a/src/main/scala/com/test/ModuleClass.scala
           |package com.test
           |
           |class ModuleClass {
           |  def moduleMethod(): String = "test"
           |}
           |""".stripMargin
      )
      _ <- server.didOpen("a/src/main/scala/com/test/ModuleClass.scala")
      _ = assertNoDiagnostics()
      // Inspect with explicit module "a"
      res <- server.headServer.mcpQueryEngine.inspect(
        "com.test.ModuleClass",
        path = None,
        module = Some("a"),
        searchAllTargets = false,
      )
      _ = assertNoDiff(
        res.results.map(_.show).mkString("\n"),
        """|class ModuleClass
           |	 - <init>(): ModuleClass
           |	 - moduleMethod(): String
           |""".stripMargin,
      )
      _ = assertEquals(res.primaryTarget, Some("a"))
    } yield ()
  }

  test("get-source-module-with-shared-source") {
    cleanWorkspace()
    for {
      _ <- initialize(
        s"""|/metals.json
            |{
            |  "a": {"additionalSources": ["shared/Shared.scala"]},
            |  "b": {"additionalSources": ["shared/"], "dependsOn": ["c"]},
            |  "c": {}
            |}
            |/shared/Shared.scala
            |object Shared
            |
            |/a/src/main/scala/com/test/TargetClass.scala
            |package com.test
            |class TargetClass { def fromA: Int = 1 }
            |
            |/c/src/main/scala/com/test/TargetClass.scala
            |package com.test
            |class TargetClass { def fromC: Int = 2 }
            |""".stripMargin
      )
      _ <- server.server.indexingPromise.future
      // `b` owns only the shared file, which maps to `a` first.
      res = server.headServer.mcpQueryEngine.getSource(
        "com.test.TargetClass",
        module = Some("b"),
      )
      _ = assertEquals(
        res.map { case (path, _) => path },
        Some(server.toPath("c/src/main/scala/com/test/TargetClass.scala")),
      )
    } yield ()
  }

  test("get-source-no-module-with-shared-source") {
    cleanWorkspace()
    for {
      _ <- initialize(
        s"""|/metals.json
            |{
            |  "a": {"additionalSources": ["shared/Shared.scala"]},
            |  "b": {"additionalSources": ["shared/"], "dependsOn": ["c"]},
            |  "c": {}
            |}
            |/shared/Shared.scala
            |object Shared
            |
            |/a/src/main/scala/com/test/TargetClass.scala
            |package com.test
            |class TargetClass { def fromA: Int = 1 }
            |
            |/c/src/main/scala/com/test/TargetClass.scala
            |package com.test
            |class TargetClass { def fromC: Int = 2 }
            |""".stripMargin
      )
      _ <- server.server.indexingPromise.future
      inspected <- server.headServer.mcpQueryEngine.inspect(
        "com.test.TargetClass",
        path = None,
      )
      withoutModule = server.headServer.mcpQueryEngine.getSource(
        "com.test.TargetClass"
      )
      withInspectedModule = server.headServer.mcpQueryEngine.getSource(
        "com.test.TargetClass",
        module = inspected.primaryTarget,
      )
      _ = assertEquals(
        withoutModule.map { case (path, _) => path },
        withInspectedModule.map { case (path, _) => path },
      )
    } yield ()
  }

  test("inspect-headless-multiple-modules") {
    cleanWorkspace()
    for {
      _ <- initialize(
        s"""
           |/metals.json
           |{"a": {}, "b": {}}
           |/a/src/main/scala/com/test/OtherClass.scala
           |package com.test
           |
           |class OtherClass
           |
           |/b/src/main/scala/com/test/TargetClass.scala
           |package com.test
           |
           |class TargetClass {
           |  def targetMethod(): Int = 42
           |}
           |""".stripMargin
      )
      _ <- server.server.indexingPromise.future
      _ <- server.didOpen("a/src/main/scala/com/test/OtherClass.scala")
      _ <- server.didOpen("b/src/main/scala/com/test/TargetClass.scala")
      _ = assertNoDiagnostics()
      focusedPath = server.toPath("b/src/main/scala/com/test/TargetClass.scala")
      otherPath = server.toPath("a/src/main/scala/com/test/OtherClass.scala")
      focused <- server.headServer.mcpQueryEngine.inspect(
        "com.test.TargetClass",
        path = Some(focusedPath),
      )
      byModule <- server.headServer.mcpQueryEngine.inspect(
        "com.test.TargetClass",
        path = None,
        module = Some("b"),
      )
      moduleOverridesPath <- server.headServer.mcpQueryEngine.inspect(
        "com.test.TargetClass",
        path = Some(otherPath),
        module = Some("b"),
      )
      wrongModule <- server.headServer.mcpQueryEngine.inspect(
        "com.test.TargetClass",
        path = None,
        module = Some("a"),
      )
      wrongModuleMember <- server.headServer.mcpQueryEngine.inspect(
        "com.test.TargetClass.targetMethod",
        path = None,
        module = Some("a"),
      )
      allTargets <- server.headServer.mcpQueryEngine.inspect(
        "com.test.TargetClass",
        path = None,
        searchAllTargets = true,
      )
      implicitTarget <- server.headServer.mcpQueryEngine.inspect(
        "com.test.TargetClass",
        path = None,
      )
      implicitOther <- server.headServer.mcpQueryEngine.inspect(
        "com.test.OtherClass",
        path = None,
      )
      implicitTargetMember <- server.headServer.mcpQueryEngine.inspect(
        "com.test.TargetClass.targetMethod",
        path = None,
      )
      wrongPath <- server.headServer.mcpQueryEngine.inspect(
        "com.test.TargetClass",
        path = Some(otherPath),
      )
      _ = assertEquals(implicitTarget.results, byModule.results)
      _ = assertEquals(implicitTarget.primaryTarget, Some("b"))
      _ = assertEquals(implicitOther.primaryTarget, Some("a"))
      // Each class lives in one module, so one lookup needs the fallback.
      _ = assert(implicitOther.results.nonEmpty)
      _ = assert(implicitTargetMember.results.nonEmpty)
      _ = assertEquals(wrongPath.results, Nil)
      _ = assertEquals(byModule.results, focused.results)
      _ = assertEquals(moduleOverridesPath.results, byModule.results)
      _ = assertEquals(byModule.primaryTarget, Some("b"))
      _ = assertEquals(wrongModule.results, Nil)
      _ = assertEquals(wrongModuleMember.results, Nil)
      _ = assertEquals(allTargets.results, byModule.results)
      _ = assertEquals(allTargets.searchedTargets.sorted, List("a", "b"))
      missing <- server.headServer.mcpQueryEngine.inspect(
        "com.test.MissingClass",
        path = None,
        module = Some("b"),
      )
      _ = assertEquals(missing.results, Nil)
      _ = assertEquals(
        missing.show,
        "Symbol not found (searched targets: b)",
      )
      implicitMissing <- server.headServer.mcpQueryEngine.inspect(
        "com.test.MissingClass",
        path = None,
      )
      _ = assertEquals(implicitMissing.searchedTargets.sorted, List("a", "b"))
    } yield ()
  }

  test("docstrings-with-module") {
    cleanWorkspace()
    for {
      _ <- initialize(
        s"""
           |/metals.json
           |{
           |  "a": {},
           |  "b": {}
           |}
           |/a/src/main/scala/com/module_a/DocA.scala
           |package com.module_a
           |
           |class DocA {
           |  /**
           |   * Method in module A.
           |   * @return greeting from A
           |   */
           |  def greetA(): String = "Hello from A"
           |}
           |
           |/b/src/main/scala/com/module_b/DocB.scala
           |package com.module_b
           |
           |class DocB {
           |  /**
           |   * Method in module B.
           |   * @return greeting from B
           |   */
           |  def greetB(): String = "Hello from B"
           |}
           |""".stripMargin
      )
      _ <- server.didOpen("a/src/main/scala/com/module_a/DocA.scala")
      _ <- server.didOpen("b/src/main/scala/com/module_b/DocB.scala")
      _ = assertNoDiagnostics()
      // Get docs for DocA using explicit module "a"
      resA = server.headServer.mcpQueryEngine.getDocumentation(
        "com.module_a.DocA.greetA",
        path = None,
        module = Some("a"),
      )
      _ = assertNoDiff(
        resA.map(_.show).getOrElse(""),
        """|Method in module A.
           |
           |@returns greeting from A
           |""".stripMargin,
      )
      // Get docs for DocB using explicit module "b"
      resB = server.headServer.mcpQueryEngine.getDocumentation(
        "com.module_b.DocB.greetB",
        path = None,
        module = Some("b"),
      )
      _ = assertNoDiff(
        resB.map(_.show).getOrElse(""),
        """|Method in module B.
           |
           |@returns greeting from B
           |""".stripMargin,
      )
    } yield ()
  }

  test("usages-with-module") {
    cleanWorkspace()
    for {
      _ <- initialize(
        s"""
           |/metals.json
           |{
           |  "a": {},
           |  "b": {"dependsOn": ["a"]}
           |}
           |/a/src/main/scala/com/shared/SharedUtil.scala
           |package com.shared
           |
           |object SharedUtil {
           |  def sharedMethod(x: Int): Int = x * 2
           |}
           |
           |/a/src/main/scala/com/shared/SharedConsumer.scala
           |package com.shared
           |
           |object SharedConsumer {
           |  def useShared = SharedUtil.sharedMethod(5)
           |}
           |
           |/b/src/main/scala/com/app/AppConsumer.scala
           |package com.app
           |
           |import com.shared.SharedUtil
           |
           |object AppConsumer {
           |  def useFromApp = SharedUtil.sharedMethod(10)
           |}
           |""".stripMargin
      )
      _ <- server.server.indexingPromise.future
      _ <- server.didOpen("a/src/main/scala/com/shared/SharedUtil.scala")
      _ <- server.didOpen("b/src/main/scala/com/app/AppConsumer.scala")
      _ = assertNoDiagnostics()
      // Get usages with explicit module "a"
      _ = assertNoDiff(
        server.headServer.mcpQueryEngine
          .getUsages(
            "com.shared.SharedUtil.sharedMethod",
            path = None,
            module = Some("a"),
          )
          .show(server.workspace),
        s"""|${Path.of("a/src/main/scala/com/shared/SharedConsumer.scala")}:4
            |${Path.of("a/src/main/scala/com/shared/SharedUtil.scala")}:4
            |${Path.of("b/src/main/scala/com/app/AppConsumer.scala")}:6
            |""".stripMargin,
      )
    } yield ()
  }

  test("usages-module-without-sources") {
    cleanWorkspace()
    for {
      _ <- initialize(
        s"""|/metals.json
            |{"a": {}, "b": {"dependsOn": ["a"]}}
            |/a/src/main/scala/com/test/Thing.scala
            |package com.test
            |class Thing {
            |  def method: Int = 42
            |}
            |/a/src/main/scala/com/test/Use.scala
            |package com.test
            |object Use { val value = new Thing().method }
            |""".stripMargin
      )
      _ <- server.server.indexingPromise.future
      _ <- server.didOpen("a/src/main/scala/com/test/Thing.scala")
      _ = assertNoDiff(
        server.headServer.mcpQueryEngine
          .getUsages(
            "com.test.Thing.method",
            path = None,
            module = Some("b"),
          )
          .show(server.workspace),
        s"""|${Path.of("a/src/main/scala/com/test/Thing.scala")}:3
            |${Path.of("a/src/main/scala/com/test/Use.scala")}:2
            |""".stripMargin,
      )
    } yield ()
  }

  test("inspect-searchAllTargets") {
    cleanWorkspace()
    for {
      _ <- initialize(
        s"""
           |/metals.json
           |{"a": {}}
           |/a/src/main/scala/com/test/SearchClass.scala
           |package com.test
           |
           |class SearchClass {
           |  def searchMethod(): Int = 42
           |}
           |""".stripMargin
      )
      _ <- server.didOpen("a/src/main/scala/com/test/SearchClass.scala")
      _ = assertNoDiagnostics()
      // Inspect with searchAllTargets=true (single module)
      res <- server.headServer.mcpQueryEngine.inspect(
        "com.test.SearchClass",
        path = None,
        module = None,
        searchAllTargets = true,
      )
      _ = assertNoDiff(
        res.results.map(_.show).mkString("\n"),
        """|class SearchClass
           |	 - <init>(): SearchClass
           |	 - searchMethod(): Int
           |""".stripMargin,
      )
      // Verify at least one target was searched
      _ = assert(
        res.searchedTargets.nonEmpty,
        s"Expected at least 1 searched target, got: ${res.searchedTargets}",
      )
    } yield ()
  }

  test("inspect-invalid-module-fallback") {
    cleanWorkspace()
    for {
      _ <- initialize(
        s"""
           |/metals.json
           |{"a": {}}
           |/a/src/main/scala/com/test/FallbackClass.scala
           |package com.test
           |
           |class FallbackClass {
           |  def fallbackMethod(): Int = 99
           |}
           |""".stripMargin
      )
      _ <- server.didOpen("a/src/main/scala/com/test/FallbackClass.scala")
      _ = assertNoDiagnostics()
      // Call with invalid module name - should fall back to smart fallback
      res <- server.headServer.mcpQueryEngine.inspect(
        "com.test.FallbackClass",
        path = None,
        module = Some("nonexistent-module"),
        searchAllTargets = false,
      )
      _ = assertNoDiff(
        res.results.map(_.show).mkString("\n"),
        """|class FallbackClass
           |	 - <init>(): FallbackClass
           |	 - fallbackMethod(): Int
           |""".stripMargin,
      )
      _ = assertEquals(res.primaryTarget, Some("a"))
    } yield ()
  }

  test("get-source") {
    cleanWorkspace()
    for {
      _ <- initialize(
        s"""
           |/metals.json
           |{"a": {}}
           |/a/src/main/scala/Main.scala
           |object Main
           |""".stripMargin
      )
      _ <- server.didOpen("a/src/main/scala/Main.scala")
      _ = assertNoDiagnostics()
      path = server.toPath("a/src/main/scala/Main.scala")
      // Default (detailed=false): shortened bodies with ???
      resShort = server.headServer.mcpQueryEngine.getSource(
        "scala.util.DynamicVariable",
        Some(path),
        module = None,
        detailed = false,
      )
      _ = resShort match {
        case Some((resPath, contents)) =>
          assertNoDiff(resPath.toString, "/scala/util/DynamicVariable.scala")
          assertNoDiff(
            contents,
            """|package scala
               |package util
               |import java.lang.InheritableThreadLocal
               |class DynamicVariable[T](init: T) {
               |  private[this] val tl = ???
               |  /** Retrieve the current value */
               |  def value: T = ???
               |  /** Set the value of the variable while executing the specified
               |    * thunk.
               |    *
               |    * @param newval The value to which to set the variable
               |    * @param thunk The code to evaluate under the new setting
               |    */
               |  def withValue[S](newval: T)(thunk: => S): S = ???
               |  /** Change the currently bound value, discarding the old value.
               |    * Usually withValue() gives better semantics.
               |    */
               |  def value_=(newval: T) = ???
               |  override def toString: String = ???
               |}
               |""".stripMargin,
          )
        case None =>
          fail(
            "Source should be found for scala.util.DynamicVariable (detailed)"
          )
      }
      // detailed=true: full method bodies
      resFull = server.headServer.mcpQueryEngine.getSource(
        "scala.util.DynamicVariable",
        Some(path),
        module = None,
        detailed = true,
      )
      _ = resFull match {
        case Some((resPath, contents)) =>
          assertNoDiff(resPath.toString, "/scala/util/DynamicVariable.scala")
          assertNoDiff(
            contents,
            fullDynamicVariableSource,
          )
        case None =>
          fail(
            "Source should be found for scala.util.DynamicVariable (detailed)"
          )
      }
      // Get source via a method - should return the containing file
      methodRes = server.headServer.mcpQueryEngine.getSource(
        "scala.util.DynamicVariable.value",
        Some(path),
      )
      _ = methodRes match {
        case Some((resPath, contents)) =>
          assertNoDiff(resPath.toString, "/scala/util/DynamicVariable.scala")
          assertNoDiff(
            contents,
            """|package scala
               |package util
               |import java.lang.InheritableThreadLocal
               |class DynamicVariable[T](init: T) {
               |  private[this] val tl = ???
               |  /** Retrieve the current value */
               |  def value: T = ???
               |  /** Set the value of the variable while executing the specified
               |    * thunk.
               |    *
               |    * @param newval The value to which to set the variable
               |    * @param thunk The code to evaluate under the new setting
               |    */
               |  def withValue[S](newval: T)(thunk: => S): S = ???
               |  /** Change the currently bound value, discarding the old value.
               |    * Usually withValue() gives better semantics.
               |    */
               |  def value_=(newval: T) = ???
               |  override def toString: String = ???
               |}
               |""".stripMargin,
          )
        case None =>
          fail("Source should be found for scala.util.DynamicVariable.value")
      }
    } yield ()
  }

  test("get-source-java-dependency-shortened") {
    cleanWorkspace()
    for {
      _ <- initialize(
        s"""
           |/metals.json
           |{"a": {}}
           |/a/src/main/scala/Main.scala
           |object Main
           |""".stripMargin
      )
      _ <- server.didOpen("a/src/main/scala/Main.scala")
      _ = assertNoDiagnostics()
      res = server.headServer.mcpQueryEngine.getSource(
        "java.nio.file.FileTreeIterator",
        Some(server.toPath("a/src/main/scala/Main.scala")),
        module = None,
        detailed = false,
      )
      _ = res match {
        case Some((resPath, contents)) =>
          assertNoDiff(
            resPath.toString,
            "/java.base/java/nio/file/FileTreeIterator.java",
          )
          assertContains(contents, "private void fetchNextIfNeeded() {}")
        case None =>
          fail(
            "Source should be found for java.nio.file.FileTreeIterator"
          )
      }
      res2 = server.headServer.mcpQueryEngine.getSource(
        "java.nio.file.FileTreeIterator",
        Some(server.toPath("a/src/main/scala/Main.scala")),
        module = None,
        detailed = true,
      )
      _ = res2 match {
        case Some((resPath, contents)) =>
          assertNoDiff(
            resPath.toString,
            "/java.base/java/nio/file/FileTreeIterator.java",
          )
          assertContains(
            contents,
            "FileTreeWalker.Event ev = walker.next();".stripMargin,
          )
        case None =>
          fail(
            "Source should be found for java.nio.file.FileTreeIterator"
          )
      }
    } yield ()
  }

  test("get-source-module-dependency-not-on-inferred-target") {
    cleanWorkspace()
    for {
      _ <- initialize(
        s"""
           |/metals.json
           |{
           |  "a": {},
           |  "b": {"libraryDependencies": ["com.lihaoyi::sourcecode:0.1.7"]}
           |}
           |/a/src/main/scala/com/module_a/OnlyA.scala
           |package com.module_a
           |
           |class OnlyA
           |/b/src/main/scala/com/module_b/OnlyB.scala
           |package com.module_b
           |
           |class OnlyB
           |""".stripMargin
      )
      _ <- server.didOpen("a/src/main/scala/com/module_a/OnlyA.scala")
      _ = assertNoDiagnostics()

      // `sourcecode` is only on module "b"'s classpath, but the path in focus
      // belongs to module "a" - exact search must fall back to every target.
      res = server.headServer.mcpQueryEngine.getSource(
        "sourcecode.Enclosing",
        Some(server.toPath("a/src/main/scala/com/module_a/OnlyA.scala")),
        module = None,
        detailed = false,
      )
      _ = res match {
        case Some((resPath, _)) =>
          // `Enclosing` is declared alongside `Name`, `File`, `Line`, etc.
          // in `SourceContext.scala`, not in a file of its own.
          assertNoDiff(resPath.toString, "/sourcecode/SourceContext.scala")
        case None =>
          fail(
            "Source should be found for sourcecode.Enclosing even though " +
              "it is only declared on module \"b\""
          )
      }
    } yield ()
  }

  test("get-source-module-dependency-shadowed-by-local-package") {
    cleanWorkspace()
    for {
      _ <- initialize(
        s"""
           |/metals.json
           |{
           |  "a": {},
           |  "b": {"libraryDependencies": ["com.lihaoyi::sourcecode:0.1.7"]}
           |}
           |/a/src/main/scala/sourcecode/Marker.scala
           |package sourcecode
           |
           |class Marker
           |/b/src/main/scala/com/module_b/OnlyB.scala
           |package com.module_b
           |
           |class OnlyB
           |""".stripMargin
      )
      _ <- server.didOpen("a/src/main/scala/sourcecode/Marker.scala")
      _ = assertNoDiagnostics()

      // module "a" declares a `sourcecode` package, which matches the query
      // but has no definition to show - exact search must still fall back
      // to every target instead of stopping at that package-only match.
      res = server.headServer.mcpQueryEngine.getSource(
        "sourcecode.Enclosing",
        Some(server.toPath("a/src/main/scala/sourcecode/Marker.scala")),
        module = None,
        detailed = false,
      )
      _ = res match {
        case Some((resPath, _)) =>
          // `Enclosing` is declared alongside `Name`, `File`, `Line`, etc.
          // in `SourceContext.scala`, not in a file of its own.
          assertNoDiff(resPath.toString, "/sourcecode/SourceContext.scala")
        case None =>
          fail(
            "Source should be found for sourcecode.Enclosing even though " +
              "module \"a\" has a same-named package with no definition"
          )
      }
    } yield ()
  }

  test("get-documentation-module-dependency-not-on-inferred-target") {
    cleanWorkspace()
    for {
      _ <- initialize(
        s"""
           |/metals.json
           |{
           |  "a": {},
           |  "b": {"libraryDependencies": ["com.lihaoyi::sourcecode:0.1.7"]}
           |}
           |/a/src/main/scala/com/module_a/OnlyA.scala
           |package com.module_a
           |
           |class OnlyA
           |/b/src/main/scala/com/module_b/OnlyB.scala
           |package com.module_b
           |
           |class OnlyB
           |""".stripMargin
      )
      _ <- server.didOpen("a/src/main/scala/com/module_a/OnlyA.scala")
      _ = assertNoDiagnostics()

      // Same fallback must apply to get-docs, which currently has no
      // dependency-symbol coverage at all.
      res = server.headServer.mcpQueryEngine.getDocumentation(
        "sourcecode.Enclosing",
        Some(server.toPath("a/src/main/scala/com/module_a/OnlyA.scala")),
        module = None,
      )
      _ = res match {
        case Some(result) =>
          assertNoDiff(result.path, "sourcecode.Enclosing")
        case None =>
          fail(
            "Documentation lookup should be found for sourcecode.Enclosing " +
              "even though it is only declared on module \"b\""
          )
      }
    } yield ()
  }

  def timed[T](f: => T): T = {
    val start = System.currentTimeMillis()
    val res = f
    val time = System.currentTimeMillis() - start
    scribe.info(s"Time taken: ${time}ms")
    res
  }

  private val fullDynamicVariableSource =
    """|/*
       | * Scala (https://www.scala-lang.org)
       | *
       | * Copyright EPFL and Lightbend, Inc. dba Akka
       | *
       | * Licensed under Apache License 2.0
       | * (http://www.apache.org/licenses/LICENSE-2.0).
       | *
       | * See the NOTICE file distributed with this work for
       | * additional information regarding copyright ownership.
       | */
       |
       |package scala
       |package util
       |
       |import java.lang.InheritableThreadLocal
       |
       |/** `DynamicVariables` provide a binding mechanism where the current
       | *  value is found through dynamic scope, but where access to the
       | *  variable itself is resolved through static scope.
       | *
       | *  The current value can be retrieved with the value method. New values
       | *  should be pushed using the `withValue` method. Values pushed via
       | *  `withValue` only stay valid while the `withValue`'s second argument, a
       | *  parameterless closure, executes. When the second argument finishes,
       | *  the variable reverts to the previous value.
       | *
       | *  {{{
       | *  someDynamicVariable.withValue(newValue) {
       | *    // ... code called in here that calls value ...
       | *    // ... will be given back the newValue ...
       | *  }
       | *  }}}
       | *
       | *  Each thread gets its own stack of bindings.  When a
       | *  new thread is created, the `DynamicVariable` gets a copy
       | *  of the stack of bindings from the parent thread, and
       | *  from then on the bindings for the new thread
       | *  are independent of those for the original thread.
       | */
       |class DynamicVariable[T](init: T) {
       |  private[this] val tl = new InheritableThreadLocal[T] {
       |    override def initialValue: T with AnyRef = init.asInstanceOf[T with AnyRef]
       |  }
       |
       |  /** Retrieve the current value */
       |  def value: T = tl.get.asInstanceOf[T]
       |
       |  /** Set the value of the variable while executing the specified
       |    * thunk.
       |    *
       |    * @param newval The value to which to set the variable
       |    * @param thunk The code to evaluate under the new setting
       |    */
       |  def withValue[S](newval: T)(thunk: => S): S = {
       |    val oldval = value
       |    tl set newval
       |
       |    try thunk
       |    finally tl set oldval
       |  }
       |
       |  /** Change the currently bound value, discarding the old value.
       |    * Usually withValue() gives better semantics.
       |    */
       |  def value_=(newval: T) = tl set newval
       |
       |  override def toString: String = "DynamicVariable(" + value + ")"
       |}
       |""".stripMargin

}
