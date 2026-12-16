package tests.bazel

import java.util.concurrent.TimeUnit

import scala.concurrent.Future
import scala.concurrent.duration.*

import scala.meta.internal.builds.ShellRunner
import scala.meta.internal.metals.BuildInfo as V
import scala.meta.internal.metals.DebugUnresolvedTestClassParams
import scala.meta.internal.metals.JsonParser.*
import scala.meta.internal.metals.Messages
import scala.meta.internal.metals.MetalsEnrichments.*
import scala.meta.internal.metals.ScalaTestSuiteSelection
import scala.meta.internal.metals.ScalaTestSuites
import scala.meta.internal.metals.config.AutoImportBuildKind
import scala.meta.internal.metals.config.JavaSymbolLoaderConfig
import scala.meta.internal.metals.config.ReferenceProviderConfig
import scala.meta.internal.metals.config.UserConfiguration
import scala.meta.internal.metals.config.WorkspaceSymbolProviderConfig
import scala.meta.internal.metals.debug.DebugWorkspaceLayout
import scala.meta.internal.metals.mbt.MbtBuildServer
import scala.meta.internal.metals.testProvider.TestExplorerEvent
import scala.meta.io.AbsolutePath

import ch.epfl.scala.bsp4j.DebugSessionParamsDataKind
import ch.epfl.scala.bsp4j.ScalaMainClass
import ch.epfl.scala.bsp4j.TestParamsDataKind
import tests.BaseBazelServerSuite
import tests.BaseDapSuite
import tests.BazelBuildLayout
import tests.MbtTestInitializer

class BazelDapMbtLspSuite
    extends BaseDapSuite(
      "bazel-mbt-dap",
      MbtTestInitializer,
      BazelBuildLayout,
    )
    with BaseBazelServerSuite {

  private val bazelVersion = "8.2.1"

  override def userConfig: UserConfiguration =
    super.userConfig.copy(
      presentationCompilerDiagnostics = true,
      buildOnChange = false,
      buildOnFocus = false,
      workspaceSymbolProvider = WorkspaceSymbolProviderConfig.MBT,
      javaSymbolLoader = JavaSymbolLoaderConfig.TurbineClasspath,
      referenceProvider = ReferenceProviderConfig.MBT,
      preferredBuildServer = Some(MbtBuildServer.name),
      autoImportBuilds = AutoImportBuildKind.All,
    )

  override def initializeGitRepo: Boolean = true

  // Each test workspace starts its own Bazel server, shut it down so they
  // don't accumulate and exhaust the CI runner's memory.
  override def afterEach(context: AfterEach): Unit = {
    super.afterEach(context)
    cleanBazelServer()
  }

  private def awaitMbtTestClassDiscovery(testFile: String): Future[Unit] = {
    val metals = server.server
    val targets = metals.buildTargets.allBuildTargetIds
    for {
      _ <- server.didSave(testFile)
      _ <- metals.mbtSymbolSearch.recompileTurbineClasspath()
      _ <- metals.buildTargetClasses.rebuildIndex(targets)
      _ <- server.waitFor(TimeUnit.SECONDS.toMillis(10))
    } yield ()
  }

  private def pinMaven(workspace: AbsolutePath): Unit = {
    workspace.resolve("maven_install.json").touch()
    ShellRunner.runSync(
      List("bazel", "run", "@maven//:pin"),
      workspace,
      redirectErrorOutput = false,
      timeout = 1.minute,
    )
  }

  private def bazelWorkspaceLayout: String =
    """|/.bazelproject
       |targets:
       |    //...
       |
       |/app/BUILD
       |java_binary(
       |    name = "main",
       |    srcs = ["Main.java"],
       |    main_class = "app.Main",
       |)
       |
       |/app/Main.java
       |package app;
       |
       |public class Main {
       |  public static void main(String[] args) {
       |    String foo = System.getProperty("property", "");
       |    String bar = args.length > 0 ? args[0] : "";
       |    System.out.print(foo + bar);
       |    System.exit(0);
       |  }
       |}
       |""".stripMargin

  test("bazel-mbt-test-session", maxRetry = 3) {
    client.selectedServer = Messages.ChooseBuildServer.mbt
    cleanWorkspace()

    for {
      _ <- initialize(
        BazelBuildLayout(
          bazelTestWorkspaceLayout,
          V.scala213,
          bazelVersion,
          List("junit:junit:4.13.2"),
        ),
        runAdditionalCommands = pinMaven,
      )
      _ <- server.headServer.connectionProvider.buildServerPromise.future
      _ <- server.didOpen("test/FooTest.java")
      _ <- awaitMbtTestClassDiscovery("test/FooTest.java")
      debugger <- server.startDebuggingUnresolved(
        new DebugUnresolvedTestClassParams("test.FooTest").toJson
      )
      _ <- debugger.initialize
      _ <- debugger.launch
      _ <- debugger.configurationDone
      _ <- debugger.shutdown
      output <- debugger.allOutput
    } yield assertContains(output, "OK (1 test)")
  }

  test("bazel-mbt-scalatest-test-selection", maxRetry = 3) {
    client.selectedServer = Messages.ChooseBuildServer.mbt
    cleanWorkspace()

    for {
      _ <- initialize(
        BazelBuildLayout(
          scalatestSelectionLayout,
          V.scala213,
          bazelVersion,
          List("org.scalatest:scalatest_2.13:3.2.19"),
          includeScalatest = true,
        ),
        runAdditionalCommands = pinMaven,
      )
      _ <- server.headServer.connectionProvider.buildServerPromise.future
      _ <- server.didOpen("test/FooSpec.scala")
      _ <- awaitMbtTestClassDiscovery("test/FooSpec.scala")
      // Confirms the candidate test class via semanticdb, which populates
      // its test framework, that we need to know to run `bazel` with the right args
      _ <- server.discoverTestSuites(
        List("test/FooSpec.scala"),
        uri = Some(server.toPath("test/FooSpec.scala").toURI.toString),
      )
      debugger <- server.startDebugging(
        "//test",
        TestParamsDataKind.SCALA_TEST_SUITES_SELECTION,
        ScalaTestSuites(
          List(
            ScalaTestSuiteSelection("test.FooSpec", List("foo test").asJava)
          ).asJava,
          Nil.asJava,
          Nil.asJava,
          Nil.asJava,
        ),
      )
      _ <- debugger.initialize
      _ <- debugger.launch
      _ <- debugger.configurationDone
      _ <- debugger.shutdown
      output <- debugger.allOutput
    } yield {
      assertContains(output, "foo test")
      assert(!output.contains("bar test"), "unselected test must not have run")
    }
  }

  test("bazel-mbt-scalatest-cross-namespace-fixture", maxRetry = 3) {
    client.selectedServer = Messages.ChooseBuildServer.mbt
    cleanWorkspace()

    for {
      _ <- initialize(
        BazelBuildLayout(
          crossFileFixtureLayout,
          V.scala213,
          bazelVersion,
          List("org.scalatest:scalatest_2.13:3.2.19"),
          includeScalatest = true,
        ),
        runAdditionalCommands = pinMaven,
      )
      _ <- server.headServer.connectionProvider.buildServerPromise.future
      // Only the spec is opened here. `IndirectFixture` lives in a
      // different file, whose semanticdb is never generated ahead of time.
      // This reproduces the MBT bug where scalatest style inference couldn't
      // follow inheritance across file boundaries.
      _ <- server.didOpen("test/FooFixtureSpec.scala")
      _ <- awaitMbtTestClassDiscovery("test/FooFixtureSpec.scala")
      updates <- server.discoverTestSuites(
        List("test/FooFixtureSpec.scala"),
        uri = Some(server.toPath("test/FooFixtureSpec.scala").toURI.toString),
      )
    } yield {
      val testCaseNames = for {
        update <- updates
        addTestCases <- update.events.asScala.collect {
          case add: TestExplorerEvent.AddTestCases => add
        }
        testCase <- addTestCases.testCases.asScala
      } yield testCase.name
      assert(
        testCaseNames.contains("A Foo should do foo test"),
        s"expected test case not found, got: $testCaseNames",
      )
    }
  }

  test("bazel-mbt-test-breakpoint") {
    client.selectedServer = Messages.ChooseBuildServer.mbt
    cleanWorkspace()

    val debugLayout = DebugWorkspaceLayout(
      """|/test/FooTest2.java
         |package test;
         |
         |import org.junit.Test;
         |import static org.junit.Assert.*;
         |
         |public class FooTest2 {
         |  @Test
         |  public void testAddition() {
         |    int result = 2 + 2;
         |>>  assertEquals(4, result);
         |  }
         |}
         |""".stripMargin,
      workspace,
    )

    val navigator = navigateExpectedBreakpoints(debugLayout)

    val testBuildFile =
      """|/test/BUILD
         |java_test(
         |    name = "FooTest2",
         |    srcs = ["FooTest2.java"],
         |    test_class = "test.FooTest2",
         |    deps = ["@maven//:junit_junit"],
         |)
         |""".stripMargin

    for {
      _ <- initialize(
        BazelBuildLayout(
          s"""|/.bazelproject
              |targets:
              |    //...
              |
              |$testBuildFile
              |${debugLayout.toString}
              |""".stripMargin,
          V.scala213,
          bazelVersion,
          List("junit:junit:4.13.2"),
        ),
        runAdditionalCommands = pinMaven,
      )
      _ <- server.headServer.connectionProvider.buildServerPromise.future
      _ <- server.didOpen("test/FooTest2.java")
      _ <- awaitMbtTestClassDiscovery("test/FooTest2.java")
      debugger <- server.startDebuggingUnresolved(
        new DebugUnresolvedTestClassParams("test.FooTest2").toJson,
        navigator,
      )
      _ <- debugger.initialize
      _ <- debugger.launch
      _ <- setBreakpoints(debugger, debugLayout)
      _ <- debugger.configurationDone
      _ <- debugger.shutdown
      output <- debugger.allOutput
    } yield assertContains(output, "OK (1 test)")
  }

  test("bazel-mbt-debug-session") {
    client.selectedServer = Messages.ChooseBuildServer.mbt
    cleanWorkspace()

    val mainClass = new ScalaMainClass(
      "app.Main",
      List("Bar").asJava,
      List("-Dproperty=Foo").asJava,
    )

    for {
      _ <- initialize(
        BazelBuildLayout(
          bazelWorkspaceLayout,
          V.scala213,
          bazelVersion,
        )
      )
      _ <- server.headServer.connectionProvider.buildServerPromise.future
      _ <- server.didOpen("app/Main.java")
      debugger <- server.startDebugging(
        "//app",
        DebugSessionParamsDataKind.SCALA_MAIN_CLASS,
        mainClass,
      )
      _ <- debugger.initialize
      _ <- debugger.launch
      _ <- debugger.configurationDone
      _ <- debugger.shutdown
      output <- debugger.allOutput
    } yield assertContains(output, "FooBar")
  }

  test("bazel-mbt-test-multiple-test-targets-same-build-file") {
    client.selectedServer = Messages.ChooseBuildServer.mbt
    cleanWorkspace()

    for {
      _ <- initialize(
        BazelBuildLayout(
          multipleJavaTargetsLayout,
          V.scala213,
          bazelVersion,
          List("junit:junit:4.13.2"),
        ),
        runAdditionalCommands = pinMaven,
      )
      _ <- server.headServer.connectionProvider.buildServerPromise.future
      _ <- server.didOpen("test/FooTest.java")
      _ <- awaitMbtTestClassDiscovery("test/FooTest.java")
      fooDebugger <- server.startDebuggingUnresolved(
        new DebugUnresolvedTestClassParams("test.FooTest").toJson
      )
      _ <- fooDebugger.initialize
      _ <- fooDebugger.launch
      _ <- fooDebugger.configurationDone
      _ <- fooDebugger.shutdown
      fooOutput <- fooDebugger.allOutput
      _ <- server.didOpen("test/BarTest.java")
      _ <- awaitMbtTestClassDiscovery("test/BarTest.java")
      barDebugger <- server.startDebuggingUnresolved(
        new DebugUnresolvedTestClassParams("test.BarTest").toJson
      )
      _ <- barDebugger.initialize
      _ <- barDebugger.launch
      _ <- barDebugger.configurationDone
      _ <- barDebugger.shutdown
      barOutput <- barDebugger.allOutput
    } yield {
      assertContains(fooOutput, "OK (1 test)")
      assertContains(barOutput, "OK (1 test)")
    }
  }

  private def multipleJavaTargetsLayout: String =
    """|/.bazelproject
       |targets:
       |    //...
       |
       |/test/BUILD
       |java_test(
       |    name = "BarTest",
       |    srcs = ["BarTest.java"],
       |    test_class = "test.BarTest",
       |    deps = ["@maven//:junit_junit"],
       |)
       |
       |java_test(
       |    name = "FooTest",
       |    srcs = ["FooTest.java"],
       |    test_class = "test.FooTest",
       |    deps = ["@maven//:junit_junit"],
       |)
       |
       |/test/BarTest.java
       |package test;
       |
       |import org.junit.Test;
       |import static org.junit.Assert.*;
       |
       |public class BarTest {
       |  @Test
       |  public void testAddition() {
       |    assertEquals(4, 2 + 2);
       |  }
       |}
       |
       |/test/FooTest.java
       |package test;
       |
       |import org.junit.Test;
       |import static org.junit.Assert.*;
       |
       |public class FooTest {
       |  @Test
       |  public void testAddition() {
       |    assertEquals(4, 2 + 2);
       |  }
       |}
       |""".stripMargin

  private def bazelTestWorkspaceLayout: String =
    """|/.bazelproject
       |targets:
       |    //...
       |
       |/test/BUILD
       |java_test(
       |    name = "FooTest",
       |    srcs = ["FooTest.java"],
       |    test_class = "test.FooTest",
       |    deps = ["@maven//:junit_junit"],
       |)
       |
       |/test/FooTest.java
       |package test;
       |
       |import org.junit.Test;
       |import static org.junit.Assert.*;
       |
       |public class FooTest {
       |  @Test
       |  public void testAddition() {
       |    assertEquals(4, 2 + 2);
       |  }
       |}
       |""".stripMargin

  private def scalatestSelectionLayout: String =
    """|/.bazelproject
       |targets:
       |    //...
       |
       |/test/BUILD
       |load("@rules_scala//scala:scala.bzl", "scala_test")
       |
       |scala_test(
       |    name = "FooSpec",
       |    srcs = ["FooSpec.scala"],
       |    deps = ["@maven//:org_scalatest_scalatest_2_13"],
       |)
       |
       |/test/FooSpec.scala
       |package test
       |
       |import org.scalatest.funsuite.AnyFunSuite
       |
       |class FooSpec extends AnyFunSuite {
       |  test("foo test") { assert(true) }
       |  test("bar test") { fail("bar test must not run") }
       |}
       |""".stripMargin

  private def crossFileFixtureLayout: String =
    """|/.bazelproject
       |targets:
       |    //...
       |
       |/fixture/BUILD
       |load("@rules_scala//scala:scala.bzl", "scala_library")
       |
       |scala_library(
       |    name = "indirect_fixture",
       |    srcs = ["IndirectFixture.scala"],
       |    visibility = ["//visibility:public"],
       |    deps = ["@maven//:org_scalatest_scalatest_2_13"],
       |)
       |
       |/fixture/IndirectFixture.scala
       |package fixture
       |
       |import org.scalatest.Outcome
       |import org.scalatest.wordspec.FixtureAnyWordSpecLike
       |
       |trait IndirectFixture extends FixtureAnyWordSpecLike {
       |  type FixtureParam = Unit
       |  override def withFixture(test: OneArgTest): Outcome = test(())
       |}
       |
       |/test/BUILD
       |load("@rules_scala//scala:scala.bzl", "scala_test")
       |
       |scala_test(
       |    name = "FooFixtureSpec",
       |    srcs = ["FooFixtureSpec.scala"],
       |    deps = [
       |        "//fixture:indirect_fixture",
       |        "@maven//:org_scalatest_scalatest_2_13",
       |    ],
       |)
       |
       |/test/FooFixtureSpec.scala
       |package test
       |
       |import fixture.IndirectFixture
       |
       |class FooFixtureSpec extends IndirectFixture {
       |  "A Foo" should {
       |    "do foo test" in { _ =>
       |      assert(true)
       |    }
       |  }
       |}
       |""".stripMargin

}
