package tests.mbt

import java.nio.file.Files
import java.nio.file.Paths

import scala.concurrent.Await
import scala.concurrent.ExecutionContext
import scala.concurrent.duration.*

import scala.meta.internal.metals.config.UserConfiguration
import scala.meta.internal.metals.config.WorkspaceSymbolProviderConfig
import scala.meta.internal.metals.debug.TestFrameworkSymbolRegistry
import scala.meta.internal.metals.mbt.IndexingStats
import scala.meta.internal.metals.mbt.MbtWorkspaceSymbolProvider
import scala.meta.io.AbsolutePath

import bloop.config.Config.TestFramework
import munit.AnyFixture
import munit.TestOptions
import org.eclipse.lsp4j as l
import tests.CustomLoggingFixture
import tests.FileLayout
import tests.TemporaryDirectoryFixture

class MbtWorkspaceSymbolSearchSuite extends munit.FunSuite {
  case class Query(value: String, expected: String)
  val workspace = new TemporaryDirectoryFixture()
  override def munitFixtures: Seq[AnyFixture[?]] =
    List(
      workspace,
      CustomLoggingFixture.showWarnings(),
    )

  override def munitExecutionContext: ExecutionContext = ExecutionContext.global
  def formatSymbols(symbols: List[l.SymbolInformation]): String = {
    symbols
      .sortBy(s => s.getName() + s.getContainerName())
      .map(s => s"${s.getKind()} ${s.getName()} ${s.getContainerName()}")
      .mkString("\n")
  }
  def newProvider(): MbtWorkspaceSymbolProvider =
    new MbtWorkspaceSymbolProvider(
      workspace(),
      userConfig = () =>
        UserConfiguration.default.copy(
          workspaceSymbolProvider = WorkspaceSymbolProviderConfig.MBT,
          protobufLspEnabled = false,
        ),
    )(using munitExecutionContext)

  test("multi-language") {
    FileLayout.fromString(
      """|/com/Hello.scala
         |package com;
         |object Hello {
         |  def main(args: Array[String]): Unit = {
         |    println(Greeting.greet(User(name = "World", age = 20)))
         |  }
         |}
         |/com/Greeting.java
         |package com;
         |public class Greeting {
         |  enum Day { WORKDAY, WEEKEND }
         |  public static String greet(User user) {
         |    return "Hello, " + user.name + "!";
         |  }
         |}
         |/com/User.proto
         |package com;
         |message User {
         |  string name = 1;
         |  int32 age = 2;
         |}
         |/README.md
         |# Example Project
         |""".stripMargin,
      root = workspace(),
    )
    val provider = newProvider()
    workspace.executeCommand("git init -b main")
    workspace.gitCommitAllChanges()
    assertEquals(
      provider.onReindex().awaitBackgroundJobs(),
      IndexingStats(totalFiles = 3, updatedFiles = 3),
    )
    assertNoDiff(
      formatSymbols(provider.queryWorkspaceSymbol("Hel")),
      """
        |Object Hello com.
        |""".stripMargin,
    )
    assertNoDiff(
      formatSymbols(provider.queryWorkspaceSymbol("Greet")),
      """
        |Class Greeting com.
        |""".stripMargin,
    )
    val List(workday) = provider.queryWorkspaceSymbol("WORK")
    assert(clue(workday.getLocation().getRange().getStart().getLine()) > 0)
    assertNoDiff(
      formatSymbols(provider.queryWorkspaceSymbol("User")),
      """
        |Class User com.
        |""".stripMargin,
    )
    FileLayout.fromString(
      """|/com/Hello.scala
         |package com;
         |object Hello {
         |  def main(args: Array[String]): Unit = {
         |    println(Greeting.greet(User(name = "World", age = 20)))
         |  }
         |  def main2(): Unit = {
         |    println(Greeting.greet(User(name = "World", age = 20)))
         |  }
         |}
         |/com/Hello2.scala
         |package com;
         |object Hello2 {
         |  def main2(args: Array[String]): Unit = {
         |    println(Greeting.greet(User(name = "World", age = 20)))
         |  }
         |}
         |""".stripMargin,
      root = workspace(),
    )
    workspace.gitCommitAllChanges()
    assertEquals(
      provider.onReindex().awaitBackgroundJobs(),
      IndexingStats(totalFiles = 4, updatedFiles = 2),
    )
    assertNoDiff(
      formatSymbols(provider.queryWorkspaceSymbol("main")),
      """
        |Method main2 com.Hello.
        |Method main2 com.Hello2.
        |Method main com.Hello.
        |""".stripMargin,
    )
    assertEquals(
      provider.onReindex().awaitBackgroundJobs(),
      IndexingStats(totalFiles = 4, updatedFiles = 0),
    )

    // Remove a file
    Files.delete(workspace().resolve("com/Hello.scala").toNIO)
    workspace.gitCommitAllChanges()
    assertEquals(
      provider.onReindex().awaitBackgroundJobs(),
      IndexingStats(totalFiles = 3, updatedFiles = 0),
    )
    // Nothing to re-index, we only removed a file
    assertNoDiff(
      formatSymbols(provider.queryWorkspaceSymbol("main")),
      // No stale results from the deleted file
      """
        |Method main2 com.Hello2.
        |""".stripMargin,
    )
  }

  test("turbine-indexes-proto-java-package-with-protobuf-lsp-disabled") {
    FileLayout.fromString(
      """
/example/Dependency.proto
syntax = "proto3";
package example;
option java_package = "generated.example";
message Dependency {}
""",
      root = workspace(),
    )
    val proto = workspace().resolve("example/Dependency.proto")
    val provider = newProvider()
    workspace.executeCommand("git init -b main")
    workspace.gitCommitAllChanges()
    assertEquals(
      provider.onReindex().awaitBackgroundJobs(),
      IndexingStats(totalFiles = 1, updatedFiles = 1),
    )
    assert(provider.listAllPackages().containsKey("generated/example/"))
    assert(provider.document(proto).exists(_.cachedJavaOutlines.isEmpty))
    assert(provider.protoJavaOutlines(proto).nonEmpty)
  }

  test("exclude-module-info-java") {
    FileLayout.fromString(
      """|/com/Hello.java
         |package com;
         |public class Hello {}
         |/module-info.java
         |module com.example {
         |  requires java.base;
         |  exports com;
         |}
         |""".stripMargin,
      root = workspace(),
    )
    val provider = newProvider()
    workspace.executeCommand("git init -b main")
    workspace.gitCommitAllChanges()
    val stats = provider.onReindex().awaitBackgroundJobs()
    assertEquals(stats, IndexingStats(totalFiles = 2, updatedFiles = 1))
    assertEquals(
      provider.allFiles().map(_.toRelative(workspace()).toString()),
      List(Paths.get("com/Hello.java").toString()),
    )
  }

  test("exclude-module-info-java-on-did-change") {
    FileLayout.fromString(
      """|/module-info.java
         |module com.example {
         |  requires java.base;
         |}
         |""".stripMargin,
      root = workspace(),
    )
    val provider = newProvider()
    Await.result(
      provider.onDidChange(workspace().resolve("module-info.java")),
      5.seconds,
    )
    assertEquals(provider.allFiles(), Nil)
  }

  test("candidate-test-classes-junit") {
    FileLayout.fromString(
      """|/com/MyTest.java
         |package com;
         |import org.junit.Test;
         |public class MyTest {
         |  @Test
         |  public void runs() {}
         |}
         |/com/Helper.java
         |package com;
         |public class Helper {
         |  public void runs() {}
         |}
         |""".stripMargin,
      root = workspace(),
    )
    val provider = newProvider()
    workspace.executeCommand("git init -b main")
    workspace.gitCommitAllChanges()
    provider.onReindex().awaitBackgroundJobs()
    val candidates = provider.candidateTestClasses(
      _ => true,
      TestFrameworkSymbolRegistry.annotationSymbols,
      TestFrameworkSymbolRegistry.baseParentSymbols,
    )
    val relative = candidates
      .map(c => c.path.toRelative(workspace()).toString)
      .distinct
      .sorted
    assertEquals(relative, List(Paths.get("com/MyTest.java").toString()))
    assertEquals(
      candidates.map(_.candidateSymbol).toSet,
      Set("com/MyTest#"),
    )
  }

  test("candidate-test-classes-junit-inherited-from-annotated-base") {
    FileLayout.fromString(
      """|/com/BaseTest.java
         |package com;
         |import org.junit.Test;
         |public class BaseTest {
         |  @Test
         |  public void runs() {}
         |}
         |/com/SubTest.java
         |package com;
         |public class SubTest extends BaseTest {}
         |/com/Helper.java
         |package com;
         |public class Helper {}
         |""".stripMargin,
      root = workspace(),
    )
    val provider = newProvider()
    workspace.executeCommand("git init -b main")
    workspace.gitCommitAllChanges()
    provider.onReindex().awaitBackgroundJobs()
    val candidates = provider.candidateTestClasses(
      _ => true,
      TestFrameworkSymbolRegistry.annotationSymbols,
      TestFrameworkSymbolRegistry.baseParentSymbols,
    )
    val relative = candidates
      .map(c => c.path.toRelative(workspace()).toString)
      .distinct
      .sorted
    assertEquals(
      relative,
      List(
        Paths.get("com/BaseTest.java").toString(),
        Paths.get("com/SubTest.java").toString(),
      ),
    )
    assertEquals(
      candidates.map(_.candidateSymbol).toSet,
      Set("com/BaseTest#", "com/SubTest#"),
    )
  }

  test("candidate-test-classes-junit-inherited-scala") {
    FileLayout.fromString(
      """|/example/BaseTest.scala
         |package example
         |class BaseTest {
         |  @org.junit.Test
         |  def runs(): Unit = ()
         |}
         |/example/SubTest.scala
         |package example
         |class SubTest extends BaseTest
         |/example/Unrelated.scala
         |package example
         |class Unrelated
         |""".stripMargin,
      root = workspace(),
    )
    val provider = newProvider()
    workspace.executeCommand("git init -b main")
    workspace.gitCommitAllChanges()
    provider.onReindex().awaitBackgroundJobs()
    val candidates = provider.candidateTestClasses(
      _ => true,
      TestFrameworkSymbolRegistry.annotationSymbols,
      TestFrameworkSymbolRegistry.baseParentSymbols,
    )
    val relative = candidates
      .map(c => c.path.toRelative(workspace()).toString)
      .distinct
      .sorted
    assertEquals(
      relative,
      List(
        Paths.get("example/BaseTest.scala").toString(),
        Paths.get("example/SubTest.scala").toString(),
      ),
    )
    // SubTest is only a test through BaseTest's annotations
    assertEquals(
      candidates.map(c => c.candidateSymbol -> c.framework).toSet,
      Set[(String, Option[TestFramework])](
        "example/BaseTest#" -> None,
        "example/SubTest#" -> None,
      ),
    )
  }

  test("candidate-test-classes-resolved-frameworks") {
    FileLayout.fromString(
      """|/example/MySuite.scala
         |package example
         |trait MySuite extends munit.FunSuite
         |/example/AbstractTest.scala
         |package example
         |abstract class AbstractTest extends MySuite
         |/example/FooTest.scala
         |package example
         |class FooTest extends AbstractTest
         |object FooObjectTest extends MySuite
         |class Helper
         |/example/WordTest.scala
         |package example
         |import org.scalatest.wordspec.AnyWordSpec
         |class WordTest extends AnyWordSpec with Helpers
         |""".stripMargin,
      root = workspace(),
    )
    val provider = newProvider()
    workspace.executeCommand("git init -b main")
    workspace.gitCommitAllChanges()
    provider.onReindex().awaitBackgroundJobs()
    val candidates = provider.candidateTestClasses(
      _ => true,
      TestFrameworkSymbolRegistry.annotationSymbols,
      TestFrameworkSymbolRegistry.baseParentSymbols,
    )
    assertEquals(
      candidates.map(c => c.candidateSymbol -> c.framework).toSet,
      Set[(String, Option[TestFramework])](
        "example/FooTest#" -> Some(TestFramework.munit),
        "example/FooObjectTest." -> Some(TestFramework.munit),
        "example/WordTest#" -> Some(TestFramework.ScalaTest),
      ),
    )
  }

  test("candidate-test-classes-framework-name-from-other-package") {
    FileLayout.fromString(
      """|/example/IntegrationTest.scala
         |package example
         |import org.scalatest.Suite
         |import org.scalatest.wordspec.AnyWordSpecLike
         |trait IntegrationTest extends AnyWordSpecLike { this: Suite => }
         |/example/FooTest.scala
         |package example
         |class FooTest extends IntegrationTest
         |""".stripMargin,
      root = workspace(),
    )
    val provider = newProvider()
    workspace.executeCommand("git init -b main")
    workspace.gitCommitAllChanges()
    provider.onReindex().awaitBackgroundJobs()
    val candidates = provider.candidateTestClasses(
      _ => true,
      TestFrameworkSymbolRegistry.annotationSymbols,
      TestFrameworkSymbolRegistry.baseParentSymbols,
    )
    // `Suite` isn't `munit.Suite` here, so semanticdb has to confirm it
    assertEquals(
      candidates.map(c => c.candidateSymbol -> c.framework).toSet,
      Set[(String, Option[TestFramework])](
        "example/FooTest#" -> None
      ),
    )
  }

  test("candidate-test-classes-unrelated-type-with-framework-name") {
    FileLayout.fromString(
      """|/example/MyCase.scala
         |package example
         |class MyCase extends com.acme.TestCase
         |""".stripMargin,
      root = workspace(),
    )
    val provider = newProvider()
    workspace.executeCommand("git init -b main")
    workspace.gitCommitAllChanges()
    provider.onReindex().awaitBackgroundJobs()
    val candidates = provider.candidateTestClasses(
      _ => true,
      TestFrameworkSymbolRegistry.annotationSymbols,
      TestFrameworkSymbolRegistry.baseParentSymbols,
    )
    // Not `junit.framework.TestCase`, so semanticdb has to confirm it
    assertEquals(
      candidates.map(c => c.candidateSymbol -> c.framework).toSet,
      Set[(String, Option[TestFramework])](
        "example/MyCase#" -> None
      ),
    )
  }

  test("candidate-test-classes-ambiguous-parent-name") {
    FileLayout.fromString(
      """|/example/Base.scala
         |package example
         |trait Base extends munit.FunSuite
         |/other/Base.scala
         |package other
         |trait Base
         |/example/FooTest.scala
         |package example
         |class FooTest extends Base
         |""".stripMargin,
      root = workspace(),
    )
    val provider = newProvider()
    workspace.executeCommand("git init -b main")
    workspace.gitCommitAllChanges()
    provider.onReindex().awaitBackgroundJobs()
    val candidates = provider.candidateTestClasses(
      _ => true,
      TestFrameworkSymbolRegistry.annotationSymbols,
      TestFrameworkSymbolRegistry.baseParentSymbols,
    )
    // `other.Base` wasn't reached by the search, so semanticdb decides
    assertEquals(
      candidates.map(c => c.candidateSymbol -> c.framework).toSet,
      Set[(String, Option[TestFramework])]("example/FooTest#" -> None),
    )
  }

  test("candidate-test-classes-custom-funsuite-base") {
    FileLayout.fromString(
      """|/example/MySuite.scala
         |package example
         |trait MySuite extends munit.FunSuite
         |/example/FooTest.scala
         |package example
         |class FooTest extends MySuite
         |/example/Unrelated.scala
         |package example
         |class Unrelated
         |""".stripMargin,
      root = workspace(),
    )
    val provider = newProvider()
    workspace.executeCommand("git init -b main")
    workspace.gitCommitAllChanges()
    provider.onReindex().awaitBackgroundJobs()
    val candidates = provider.candidateTestClasses(
      _ => true,
      annotationSymbols = Nil,
      baseParentSymbols = Seq("munit/FunSuite#"),
    )
    val relative = candidates
      .map(c => c.path.toRelative(workspace()).toString)
      .distinct
      .sorted
    assertEquals(
      relative,
      List(Paths.get("example/FooTest.scala").toString()),
    )
    assertEquals(
      candidates.map(_.candidateSymbol).toSet,
      Set("example/FooTest#"),
    )
  }

  test("candidate-test-classes-ignore-plain-references") {
    FileLayout.fromString(
      """|/example/FooTest.scala
         |package example
         |class FooTest extends munit.FunSuite
         |case class Config(name: String)
         |/example/App.scala
         |package example
         |class App {
         |  val config: Config = Config("app")
         |}
         |/example/JavaApp.java
         |package example;
         |public class JavaApp {
         |  Config config;
         |}
         |""".stripMargin,
      root = workspace(),
    )
    val provider = newProvider()
    workspace.executeCommand("git init -b main")
    workspace.gitCommitAllChanges()
    provider.onReindex().awaitBackgroundJobs()
    val candidates = provider.candidateTestClasses(
      _ => true,
      annotationSymbols = Nil,
      baseParentSymbols = Seq("munit/FunSuite#"),
    )
    val relative = candidates
      .map(c => c.path.toRelative(workspace()).toString)
      .distinct
      .sorted
    assertEquals(
      relative,
      List(Paths.get("example/FooTest.scala").toString()),
    )
  }

  test("candidate-test-classes-ignore-type-arguments") {
    FileLayout.fromString(
      """|/example/FooTest.scala
         |package example
         |class FooTest extends munit.FunSuite
         |case class Config(name: String)
         |/example/Configs.java
         |package example;
         |public class Configs extends java.util.ArrayList<Config> {}
         |""".stripMargin,
      root = workspace(),
    )
    val provider = newProvider()
    workspace.executeCommand("git init -b main")
    workspace.gitCommitAllChanges()
    provider.onReindex().awaitBackgroundJobs()
    val candidates = provider.candidateTestClasses(
      _ => true,
      annotationSymbols = Nil,
      baseParentSymbols = Seq("munit/FunSuite#"),
    )
    val relative = candidates
      .map(c => c.path.toRelative(workspace()).toString)
      .distinct
      .sorted
    assertEquals(
      relative,
      List(Paths.get("example/FooTest.scala").toString()),
    )
  }

  test("candidate-test-classes-java-qualified-and-generic-parents") {
    FileLayout.fromString(
      """|/example/BaseTest.java
         |package example;
         |public abstract class BaseTest<T> extends junit.framework.TestCase {}
         |/example/FooTest.java
         |package example;
         |public class FooTest extends example.BaseTest<String> {}
         |""".stripMargin,
      root = workspace(),
    )
    val provider = newProvider()
    workspace.executeCommand("git init -b main")
    workspace.gitCommitAllChanges()
    provider.onReindex().awaitBackgroundJobs()
    val candidates = provider.candidateTestClasses(
      _ => true,
      annotationSymbols = Nil,
      baseParentSymbols = Seq("junit/framework/TestCase#"),
    )
    val relative = candidates
      .map(c => c.path.toRelative(workspace()).toString)
      .distinct
      .sorted
    assertEquals(
      relative,
      List(
        Paths.get("example/BaseTest.java").toString(),
        Paths.get("example/FooTest.java").toString(),
      ),
    )
  }

  test("candidate-test-classes-ignore-java-local-classes") {
    FileLayout.fromString(
      """|/example/FooTest.java
         |package example;
         |public class FooTest extends junit.framework.TestCase {}
         |/example/Helper.java
         |package example;
         |public class Helper {
         |  void run() {
         |    class Local extends junit.framework.TestCase {}
         |  }
         |}
         |""".stripMargin,
      root = workspace(),
    )
    val provider = newProvider()
    workspace.executeCommand("git init -b main")
    workspace.gitCommitAllChanges()
    provider.onReindex().awaitBackgroundJobs()
    val candidates = provider.candidateTestClasses(
      _ => true,
      annotationSymbols = Nil,
      baseParentSymbols = Seq("junit/framework/TestCase#"),
    )
    val relative = candidates
      .map(c => c.path.toRelative(workspace()).toString)
      .distinct
      .sorted
    assertEquals(
      relative,
      List(Paths.get("example/FooTest.java").toString()),
    )
  }

  test("candidate-main-classes") {
    FileLayout.fromString(
      """|/com/Main.java
         |package com;
         |public class Main {
         |  public static void main(String[] args) {}
         |}
         |/com/Hello.scala
         |package com
         |object Hello {
         |  def main(args: Array[String]): Unit = ()
         |}
         |/com/Helper.java
         |package com;
         |public class Helper {
         |  public void other() {}
         |}
         |/com/NotApp.scala
         |package com
         |object NotApp
         |/com/MainApp.scala
         |package com
         |object MainApp extends App
         |""".stripMargin,
      root = workspace(),
    )
    val provider = newProvider()
    workspace.executeCommand("git init -b main")
    workspace.gitCommitAllChanges()
    provider.onReindex().awaitBackgroundJobs()
    val candidates = provider.candidateMainClasses(_ => true)
    val byFile = candidates
      .groupBy(_.path.toRelative(workspace()).toString)
      .view
      .mapValues(_.map(_.candidateSymbol).toSet)
      .toMap
    assertEquals(
      byFile.get(Paths.get("com/Main.java").toString()),
      Some(Set("com/Main#")),
    )
    assertEquals(
      byFile.get(Paths.get("com/Hello.scala").toString()),
      Some(Set("com/Hello.")),
    )
    assertEquals(
      byFile.get(Paths.get("com/MainApp.scala").toString()),
      Some(Set("com/MainApp.")),
    )
    assert(!byFile.contains(Paths.get("com/Helper.java").toString()))
    assert(!byFile.contains(Paths.get("com/NotApp.scala").toString()))
  }

  def manuallyTestWorkspace(
      dir: TestOptions,
      query: String,
      assertResultIncludes: String,
  ): Unit = {
    test(dir) {
      val provider = new MbtWorkspaceSymbolProvider(
        workspace = AbsolutePath(dir.name),
        userConfig = () =>
          UserConfiguration.default.copy(
            workspaceSymbolProvider = WorkspaceSymbolProviderConfig.MBT
          ),
      )(using munitExecutionContext)
      provider.onReindex()
      val result =
        formatSymbols(provider.queryWorkspaceSymbol(query))
      scribe.info(
        result.split("\n").filter(l => l.startsWith("Class ")).mkString("\n")
      )
      assert(
        clue(result).contains(assertResultIncludes)
      )
    }
  }

  // Use this helper to manually test the indexer against a real-world codebase
  manuallyTestWorkspace(
    "/tmp/test-project".ignore,
    query = "TestProjectEnum",
    assertResultIncludes = "Object TestProjectEnum ",
  )

}
