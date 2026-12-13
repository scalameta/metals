package tests.mbt

import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

import scala.collection.parallel.mutable.ParArray
import scala.concurrent.Future
import scala.util.Properties

import scala.meta.internal.metals.BuildInfo as V
import scala.meta.internal.metals.Directories
import scala.meta.internal.metals.EmptyWorkDoneProgress
import scala.meta.internal.metals.InitializationOptions
import scala.meta.internal.metals.MetalsEnrichments.*
import scala.meta.internal.metals.config.AutoImportBuildKind
import scala.meta.internal.metals.config.FallbackClasspathConfig
import scala.meta.internal.metals.config.FallbackSourcepathConfig
import scala.meta.internal.metals.config.ReferenceProviderConfig
import scala.meta.internal.metals.config.TestUserInterfaceKind
import scala.meta.internal.metals.config.UserConfiguration
import scala.meta.internal.metals.config.WorkspaceSymbolProviderConfig
import scala.meta.internal.metals.mbt.MbtBuildServer
import scala.meta.internal.metals.mbt.MbtDependencyModule
import scala.meta.internal.metals.mbt.TurbineCompiler

import com.google.turbine.diag.SourceFile
import coursierapi.Dependency
import coursierapi.Fetch
import org.eclipse.lsp4j.FileChangeType
import tests.BaseCompletionLspSuite
import tests.BuildInfo
import tests.Library
import tests.MbtJsonBuilder
import tests.TestHovers
import tests.TestingServer

/**
 * End-to-end checks for `.metals/mbt.json` with the built-in MBT BSP server:
 * connection, presentation compiler hover, goto definition, and completions
 * across two namespaces (each with multiple source files).
 */
class MbtBuildServerLspSuite
    extends BaseCompletionLspSuite("mbt-build-server")
    with TestHovers {

  override protected def initializationOptions: Option[InitializationOptions] =
    Some(InitializationOptions.Default.copy(testExplorerProvider = Some(true)))

  override def userConfig: UserConfiguration =
    super.userConfig.copy(
      fallbackScalaVersion = Some(BuildInfo.scalaVersion),
      presentationCompilerDiagnostics = true,
      buildOnChange = false,
      buildOnFocus = false,
      workspaceSymbolProvider = WorkspaceSymbolProviderConfig.MBT,
      referenceProvider = ReferenceProviderConfig.MBT,
      fallbackSourcepath = FallbackSourcepathConfig.AllSources,
      preferredBuildServer = Some(MbtBuildServer.name),
      autoImportBuilds = AutoImportBuildKind.All,
      testUserInterface = TestUserInterfaceKind.TestExplorer,
    )

  override def initializeGitRepo: Boolean = true

  private def targetIds: Set[String] =
    server.server.buildTargets.allBuildTargetIds.map(_.getUri).toSet

  if (!Properties.isWin)
    test("script-import-then-mbt-server") {
      cleanWorkspace()
      val scalaBinary =
        BuildInfo.scalaVersion.split("\\.").take(2).mkString(".")
      val xmlJarUri = Fetch
        .create()
        .withMainArtifacts()
        .withDependencies(
          Dependency
            .of("org.scala-lang.modules", s"scala-xml_$scalaBinary", "2.3.0")
            .withTransitive(false)
        )
        .fetch()
        .asScala
        .map(_.toPath.toUri.toString)
        .head
      val mbtJson =
        s"""|{
            |  "dependencyModules": [
            |    {
            |      "id": "org.scala-lang.modules:scala-xml_$scalaBinary:2.3.0",
            |      "jar": "$xmlJarUri"
            |    }
            |  ],
            |  "namespaces": {
            |    "core": {
            |      "sources": ["src/**"],
            |      "scalaVersion": "${BuildInfo.scalaVersion}",
            |      "dependencyModules": [
            |        "org.scala-lang.modules:scala-xml_$scalaBinary:2.3.0"
            |      ]
            |    }
            |  }
            |}""".stripMargin
      val script =
        s"""|#!/bin/sh
            |printf '$mbtJson' > "$$MBT_OUTPUT_FILE"
            |""".stripMargin

      for {
        _ <- initialize(
          s"""|/build.mbt.sh
              |$script
              |/src/Main.scala
              |package example
              |
              |import scala.xml.XML
              |
              |object Main {
              |  val doc = XML.loadString("<root/>")
              |}
              |""".stripMargin
        )
        _ = assertConnectedToBuildServer("MBT")
        _ <- server.didChangeWatchedFiles(".metals/mbt.json")
        _ <- server.didOpen("src/Main.scala")
        _ <- server.assertHover(
          "src/Main.scala",
          """|package example
             |
             |import scala.xml.XML
             |
             |object Main {
             |  val doc = XML.load@@String("<root/>")
             |}""".stripMargin,
          """|```scala
             |def loadString(string: String): Elem
             |```
             |""".stripMargin.hover,
        )
      } yield ()
    }

  test("mbt-munit-test-discovery") {
    cleanWorkspace()
    val mbtJson = new MbtJsonBuilder(BuildInfo.scalaVersion)
      .addScalaLibrary()
      .addDependency("org.scalameta", "munit", "0.7.29")
      .addNamespace("test", List("src/**"))
      .build()
    val testFile = "src/MunitTest.scala"

    for {
      _ <- initialize(
        s"""|/.metals/mbt.json
            |$mbtJson
            |/$testFile
            |package example
            |
            |class MunitTest extends munit.FunSuite {
            |  def complicateMethod(): Unit = {
            |    val a = 1
            |    val b = 2
            |    val c = a + b
            |    println(c)
            |  }
            |  test("ok") {}
            |}
            |""".stripMargin
      )
      _ = assertConnectedToBuildServer("MBT")
      _ <- server.didOpen(testFile)
      testSuites <- server.discoverTestSuites(List(testFile))
    } yield {
      val testEvents = testSuites.flatMap(_.events.asScala.toList)
      assertNoDiff(
        testEvents.mkString("\n"),
        s"""|AddTestSuite(example.MunitTest,MunitTest,example/MunitTest#,Location [
            |  uri = "${workspace.toURI}src/MunitTest.scala"
            |  range = Range [
            |    start = Position [
            |      line = 2
            |      character = 6
            |    ]
            |    end = Position [
            |      line = 2
            |      character = 15
            |    ]
            |  ]
            |],true)
            |""".stripMargin,
      )
    }
  }

  test("mbt-indirect-test-discovery") {
    cleanWorkspace()
    val mbtJson = new MbtJsonBuilder(BuildInfo.scalaVersion)
      .addScalaLibrary()
      .addDependency("org.scalameta", "munit", "0.7.29")
      .addNamespace("test", List("src/**"))
      .build()
    val baseTraitFile = "src/BaseSuite.scala"
    val testFile = "src/IndirectTest.scala"

    for {
      _ <- initialize(
        s"""|/.metals/mbt.json
            |$mbtJson
            |/$baseTraitFile
            |package example
            |
            |trait BaseSuite extends munit.FunSuite
            |/$testFile
            |package example
            |
            |class IndirectTest extends BaseSuite {
            |  test("ok") {}
            |}
            |""".stripMargin
      )
      _ = assertConnectedToBuildServer("MBT")
      _ <- server.didOpen(baseTraitFile)
      _ <- server.didOpen(testFile)
      testSuites <- server.discoverTestSuites(List(testFile))
    } yield {
      val testEvents = testSuites.flatMap(_.events.asScala.toList)
      assertNoDiff(
        testEvents.mkString("\n"),
        s"""|AddTestSuite(example.IndirectTest,IndirectTest,example/IndirectTest#,Location [
            |  uri = "${workspace.toURI}src/IndirectTest.scala"
            |  range = Range [
            |    start = Position [
            |      line = 2
            |      character = 6
            |    ]
            |    end = Position [
            |      line = 2
            |      character = 18
            |    ]
            |  ]
            |],true)
            |""".stripMargin,
      )
    }
  }

  test("mbt-junit-test-discovery") {
    cleanWorkspace()
    val mbtJson = new MbtJsonBuilder(BuildInfo.scalaVersion)
      .addScalaLibrary()
      .addJavaDependency("junit", "junit", "4.13.2")
      .addNamespace("test", List("src/**"))
      .build()
    val testFile = "src/JunitTest.java"

    for {
      _ <- initialize(
        s"""|/.metals/mbt.json
            |$mbtJson
            |/$testFile
            |package example;
            |
            |import org.junit.Test;
            |import static org.junit.Assert.*;
            |
            |public class JunitTest {
            |  @Test
            |  public void sampleTest() {
            |    assertTrue(true);
            |  }
            |
            |  @Test
            |  public void anotherTest() {
            |    assertEquals(2, 1 + 1);
            |  }
            |}
            |""".stripMargin
      )
      _ = assertConnectedToBuildServer("MBT")
      _ <- server.didOpen(testFile)
      testSuites <- server.discoverTestSuites(List(testFile))
    } yield {
      val testEvents = testSuites.flatMap(_.events.asScala.toList)
      assertNoDiff(
        testEvents.mkString("\n"),
        s"""|AddTestSuite(example.JunitTest,JunitTest,example/JunitTest#,Location [
            |  uri = "${workspace.toURI}src/JunitTest.java"
            |  range = Range [
            |    start = Position [
            |      line = 5
            |      character = 13
            |    ]
            |    end = Position [
            |      line = 5
            |      character = 22
            |    ]
            |  ]
            |],true)
            |""".stripMargin,
      )
    }
  }

  test("mbt-initial-focus-waits-for-targets") {
    cleanWorkspace()
    val source = "src/Main.java"
    val mbtJson = new MbtJsonBuilder(BuildInfo.scalaVersion)
      .addJavaDependency("com.google.guava", "guava", "33.5.0-jre")
      .addNamespace("main", List("src/**"))
      .build()
    writeLayout(
      s"""|/.metals/mbt.json
          |$mbtJson
          |/$source
          |package example;
          |
          |import com.google.common.collect.ImmutableList;
          |
          |public class Main {
          |  public static ImmutableList<String> names = ImmutableList.of("Alice");
          |}
          |""".stripMargin
    )

    for {
      _ <- server.initialize()
      didOpen = server.didOpen(source)
      didFocus = server.didFocus(source)
      unexpectedDiagnostics = client.nextDiagnosticsFor(
        workspace.resolve(source),
        _.nonEmpty,
      )
      _ = assert(!didFocus.isCompleted)
      _ <- server.initialized()
      _ <- server.didChangeConfiguration(userConfig.toString)
      _ <- didOpen
      _ <- didFocus
      _ = server.assertBuildServerConnection()
      _ = assert(!unexpectedDiagnostics.isCompleted)
      _ = assertNoDiagnostics()
    } yield ()
  }

  test("java-target-dependency-versions") {
    cleanWorkspace()
    def gsonJar(version: String) =
      Fetch
        .create()
        .withDependencies(
          Dependency
            .of("com.google.code.gson", "gson", version)
            .withTransitive(false)
        )
        .fetch()
        .asScala
        .head
        .toPath

    val oldJar = gsonJar("2.7")
    val newJar = gsonJar("2.13.1")
    val oldId = "com.google.code.gson:gson:2.7"
    val newId = "com.google.code.gson:gson:2.13.1"
    val newSource = "new/src/NewMain.java"
    val oldSource = "old/src/OldMain.java"
    assert(userConfig.javaSymbolLoader.isTurbineClasspath)

    for {
      _ <- initialize(
        s"""|/.metals/mbt.json
            |{
            |  "dependencyModules": [
            |    {"id": "$oldId", "jar": "${oldJar.toUri}"},
            |    {"id": "$newId", "jar": "${newJar.toUri}"}
            |  ],
            |  "namespaces": {
            |    "old": {"sources": ["old/src/**"], "dependencyModules": ["$oldId"]},
            |    "new": {"sources": ["new/src/**"], "dependencyModules": ["$newId"]}
            |  }
            |}
            |/$newSource
            |package newer;
            |import com.google.gson.JsonParser;
            |public class NewMain {
            |  Object result = JsonParser.parseString("{}");
            |}
            |/$oldSource
            |package older;
            |import com.google.gson.JsonParser;
            |public class OldMain {
            |  Object result = JsonParser.parseString("{}");
            |}
            |""".stripMargin
      )
      _ = assertConnectedToBuildServer("MBT")
      // The global fallback contains both versions; each target must use its own.
      _ = assertEquals(
        server.server.compilers.fallbackClasspaths
          .javaCompilerClasspath()
          .toSet,
        Set(oldJar, newJar),
      )
      _ <- server.didOpen(newSource)
      _ <- server.didFocus(newSource)
      _ = assert(
        client.diagnostics.contains(workspace.resolve(newSource)),
        s"No diagnostics published for $newSource",
      )
      _ = assertNoDiff(client.pathDiagnostics(newSource), "")
      _ <- server.didOpen(oldSource)
      _ <- server.didFocus(oldSource)
      _ = assert(
        client.diagnostics.contains(workspace.resolve(oldSource)),
        s"No diagnostics published for $oldSource",
      )
      oldDiagnostics = client.pathDiagnostics(oldSource)
      _ = assert(
        oldDiagnostics.contains("cannot find symbol") &&
          oldDiagnostics.contains("parseString"),
        s"Expected Gson 2.7 to reject parseString; got:\n$oldDiagnostics",
      )
    } yield ()
  }

  test("two-targets-hover-definition-completion") {
    cleanWorkspace()
    val scalaLibJarUri =
      Library
        .getScalaLibraryJarPath(BuildInfo.scalaVersion)
        .toURI
        .toString

    val mbtJson =
      s"""{
         |  "dependencyModules": [
         |    {
         |      "id": "org.scala-lang:scala-library:${BuildInfo.scalaVersion}",
         |      "jar": "$scalaLibJarUri"
         |    }
         |  ],
         |  "namespaces": {
         |    "core": {
         |      "sources": ["core/src/**"],
         |      "scalaVersion": "${BuildInfo.scalaVersion}",
         |      "dependencyModules": [
         |        "org.scala-lang:scala-library:${BuildInfo.scalaVersion}"
         |      ]
         |    },
         |    "extra": {
         |      "sources": ["extra/src/**"],
         |      "scalaVersion": "${BuildInfo.scalaVersion}",
         |      "dependencyModules": [
         |        "org.scala-lang:scala-library:${BuildInfo.scalaVersion}"
         |      ],
         |      "dependsOn": [
         |        "core"
         |      ]
         |    }
         |  }
         |}""".stripMargin

    val coreModel = "core/src/core/Model.scala"
    val coreService = "core/src/core/Service.scala"
    val extraHelper = "extra/src/extra/Helper.scala"
    val extraApp = "extra/src/extra/App.scala"

    for {
      _ <- initialize(
        s"""|/.metals/mbt.json
            |$mbtJson
            |/$coreModel
            |package core
            |
            |import core.service.Service
            |
            |object Model {
            |  def answer = Service.text
            |}
            |/$coreService
            |package core.service
            |
            |import core.Model
            |
            |object Service {
            |  def text: String = Model.answer.toString
            |}
            |/$extraHelper
            |package extra
            |
            |object Helper {
            |  def label: String = "ok"
            |}
            |/$extraApp
            |package extra
            |import core.Model
            |
            |object App {
            |  def run() = Model.answer
            |}
            |""".stripMargin
      )
      _ = assertConnectedToBuildServer("MBT")
      _ <- server.didOpen(coreModel)
      _ <- server.didOpen(coreService)
      _ <- server.didOpen(extraHelper)
      _ <- server.didOpen(extraApp)
      _ = assertNoDiagnostics()
      _ <- server.assertHover(
        coreModel,
        """|package core
           |
           |import core.service.Service
           |
           |object Model {
           |  def answ@@er = Service.text
           |}""".stripMargin,
        """|```scala
           |def answer: String
           |```
           |""".stripMargin.hover,
      )
      _ <- server.assertDefinition(
        coreService,
        "Mod@@el.answer.toString",
        s"""|$coreModel:5:8: definition
            |object Model {
            |       ^^^^^
            |""".stripMargin,
      )
      _ <- server.didFocus(coreService)
      _ <- assertCompletion(
        "def answer = Service.text@@",
        "text: String",
        filename = Some(coreModel),
      )
      _ <- server.assertHover(
        extraApp,
        """|package extra
           |import core.Model
           |
           |object App {
           |  def r@@un() = Model.answer
           |}""".stripMargin,
        """|```scala
           |def run(): String
           |```
           |""".stripMargin.hover,
      )
      _ <- server.assertDefinition(
        extraApp,
        "Mod@@el.answer",
        s"""|$coreModel:5:8: definition
            |object Model {
            |       ^^^^^
            |""".stripMargin,
      )
      _ <- server.didFocus(extraApp)
      _ <- assertCompletion(
        "def run() = Model.answer@@",
        "answer: String",
        filename = Some(extraApp),
      )
    } yield ()
  }

  test("unchanged-mbt-json-notification") {
    cleanWorkspace()
    val mbtJson = new MbtJsonBuilder(BuildInfo.scalaVersion)
      .addNamespace("core", List("src/**"))
      .build()
    bspTrace.touch()

    def reloadRequests: Int =
      bspTrace.readText.linesIterator.count(
        _.contains("Sending request 'workspace/reload")
      )

    for {
      _ <- initialize(
        s"""|/.metals/mbt.json
            |$mbtJson
            |/src/Model.scala
            |object Model
            |""".stripMargin
      )
      _ = assertConnectedToBuildServer("MBT")
      initialReloads = reloadRequests
      _ <- server.didChangeWatchedFiles(".metals/mbt.json")
      _ <- server.didChangeWatchedFiles(".metals/mbt.json")
      _ = assertEquals(reloadRequests - initialReloads, 0)
      _ = assertEquals(targetIds, Set("mbt://namespace/core"))
    } yield ()
  }

  test("mbt-json-restored-to-empty-startup-config") {
    cleanWorkspace()
    val mbtJsonPath = workspace.resolve(".metals/mbt.json")
    val emptyMbtJson = new MbtJsonBuilder(BuildInfo.scalaVersion).build()
    val nonEmptyMbtJson = new MbtJsonBuilder(BuildInfo.scalaVersion)
      .addNamespace("core", List("src/**"))
      .build()
    writeLayout("""|/src/Model.scala
                   |object Model
                   |""".stripMargin)
    Files.createDirectories(mbtJsonPath.toNIO.getParent)
    Files.writeString(mbtJsonPath.toNIO, emptyMbtJson)

    for {
      _ <- server.initialize()
      _ = Files.writeString(mbtJsonPath.toNIO, nonEmptyMbtJson)
      _ <- server.initialized()
      _ <- server.didChangeConfiguration(userConfig.toString)
      _ = assertConnectedToBuildServer("MBT")
      _ = assertEquals(targetIds, Set("mbt://namespace/core"))
      _ = Files.writeString(mbtJsonPath.toNIO, emptyMbtJson)
      _ <- server.didChangeWatchedFiles(".metals/mbt.json")
      _ = assertEquals(targetIds, Set.empty[String])
    } yield ()
  }

  test("unchanged-mbt-json-with-rebuilt-srcjar") {
    cleanWorkspace()
    val jarName = "generated.srcjar"
    val jarPath = workspace.resolve(jarName)
    val sourceName = "Generated.scala"
    val extractedSource = workspace
      .resolve(Directories.dependencies)
      .resolveZipPath(workspace.toNIO.relativize(jarPath.toNIO))
      .resolve(sourceName)
    val original = "object Generated { val value = 1 }"
    val updated = "object Generated { val value = 2 }"

    def writeJar(source: String): Unit =
      scala.util.Using.resource(
        new ZipOutputStream(Files.newOutputStream(jarPath.toNIO))
      ) { output =>
        output.putNextEntry(new ZipEntry(sourceName))
        output.write(source.getBytes(StandardCharsets.UTF_8))
        output.closeEntry()
      }

    writeJar(original)
    for {
      _ <- initialize(
        s"""|/.metals/mbt.json
            |{
            |  "namespaces": {
            |    "core": {
            |      "sources": ["src/**"],
            |      "uncheckedSources": ["$jarName"],
            |      "scalaVersion": "${BuildInfo.scalaVersion}"
            |    }
            |  }
            |}
            |/src/Main.scala
            |object Main
            |""".stripMargin
      )
      _ = assertNoDiff(extractedSource.readText, original)
      originalTime = Files.getLastModifiedTime(jarPath.toNIO)
      _ = writeJar(updated)
      _ = Files.setLastModifiedTime(
        jarPath.toNIO,
        FileTime.fromMillis(originalTime.toMillis + 2000),
      )
      _ <- server.didChangeWatchedFiles(".metals/mbt.json")
      _ = assertNoDiff(extractedSource.readText, updated)
    } yield ()
  }

  test("unchanged-mbt-json-after-unreadable-srcjar") {
    cleanWorkspace()
    val mbtJsonPath = ".metals/mbt.json"
    val jarPath = workspace.resolve("generated.srcjar")
    val sourceName = "Generated.scala"
    val extractedSource = workspace
      .resolve(Directories.dependencies)
      .resolveZipPath(workspace.toNIO.relativize(jarPath.toNIO))
      .resolve(sourceName)
    val source = "object Generated"

    def writeJar(): Unit =
      scala.util.Using.resource(
        new ZipOutputStream(Files.newOutputStream(jarPath.toNIO))
      ) { output =>
        output.putNextEntry(new ZipEntry(sourceName))
        output.write(source.getBytes(StandardCharsets.UTF_8))
        output.closeEntry()
      }

    for {
      _ <- initialize(
        s"""|/$mbtJsonPath
            |{
            |  "namespaces": {
            |    "core": {
            |      "sources": ["src/**"],
            |      "uncheckedSources": ["${jarPath.filename}"],
            |      "scalaVersion": "${BuildInfo.scalaVersion}"
            |    }
            |  }
            |}
            |/src/Main.scala
            |object Main
            |""".stripMargin
      )
      _ = Files.writeString(jarPath.toNIO, "not a ZIP archive")
      unreadableTime = Files.getLastModifiedTime(jarPath.toNIO)
      _ <- server.didChangeWatchedFiles(mbtJsonPath)
      _ = assert(!extractedSource.exists)
      _ = writeJar()
      _ = Files.setLastModifiedTime(jarPath.toNIO, unreadableTime)
      _ <- server.didChangeWatchedFiles(mbtJsonPath)
      _ = assertNoDiff(extractedSource.readText, source)
    } yield ()
  }

  test("mbt-json-change-triggers-workspace-reload") {
    cleanWorkspace()
    val initialMbtJson =
      s"""|{
          |  "namespaces": {
          |    "core": {
          |      "sources": ["core/src/**"],
          |      "scalaVersion": "${BuildInfo.scalaVersion}"
          |    }
          |  }
          |}
          |""".stripMargin
    val updatedMbtJson =
      s"""|{
          |  "namespaces": {
          |    "core": {
          |      "sources": ["core/src/**"],
          |      "scalaVersion": "${BuildInfo.scalaVersion}"
          |    },
          |    "extra": {
          |      "sources": ["extra/src/**"],
          |      "scalaVersion": "${BuildInfo.scalaVersion}",
          |      "dependsOn": ["core"]
          |    }
          |  }
          |}
          |""".stripMargin

    for {
      _ <- initialize(
        s"""|/.metals/mbt.json
            |$initialMbtJson
            |/core/src/core/Model.scala
            |package core
            |
            |object Model
            |/extra/src/extra/App.scala
            |package extra
            |
            |object App
            |""".stripMargin
      )
      _ = assertConnectedToBuildServer("MBT")
      _ = assertEquals(targetIds, Set("mbt://namespace/core"))
      _ = Files.writeString(
        workspace.resolve(".metals").resolve("mbt.json").toNIO,
        updatedMbtJson,
      )
      _ <- server.didChangeWatchedFiles(".metals/mbt.json")
      _ = assertEquals(
        targetIds,
        Set("mbt://namespace/core", "mbt://namespace/extra"),
      )
    } yield ()
  }

  test("mbt-target-update-refreshes-java-diagnostics") {
    cleanWorkspace()
    val source = "src/Main.java"
    val otherSource = "src/Other.java"
    val initialMbtJson = new MbtJsonBuilder(BuildInfo.scalaVersion)
      .addNamespace("main", List("src/**"))
      .build()
    val updatedMbtJson = new MbtJsonBuilder(BuildInfo.scalaVersion)
      .addJavaDependency("com.google.guava", "guava", "33.5.0-jre")
      .addNamespace("main", List("src/**"))
      .build()

    for {
      _ <- initialize(
        s"""|/.metals/mbt.json
            |$initialMbtJson
            |/$source
            |package example;
            |
            |import com.google.common.collect.ImmutableList;
            |
            |public class Main {
            |  public static ImmutableList<String> names = ImmutableList.of("Alice");
            |}
            |/$otherSource
            |package example;
            |
            |import com.google.common.collect.ImmutableList;
            |
            |public class Other {
            |  public static ImmutableList<String> names = ImmutableList.of("Bob");
            |}
            |""".stripMargin
      )
      _ <- server.didOpen(source)
      _ <- server.didFocus(source)
      _ <- server.didOpen(otherSource)
      _ <- server.didFocus(otherSource)
      _ = assert(
        client.workspaceDiagnostics.nonEmpty,
        "Expected diagnostics before the target classpath update",
      )
      _ = Files.writeString(
        workspace.resolve(".metals").resolve("mbt.json").toNIO,
        updatedMbtJson,
      )
      diagnosticsCleared = Future.sequence(
        List(source, otherSource).map(path =>
          client.nextDiagnosticsFor(
            workspace.resolve(path),
            _.isEmpty,
          )
        )
      )
      _ <- server.didChangeWatchedFiles(".metals/mbt.json")
      _ <- diagnosticsCleared
      _ = assertNoDiagnostics()
    } yield ()
  }

  // Run this test with virtual document support so that JDK sources are served
  // as src.zip! URIs. When a PC request arrives for such a URI, PruneJavaFile
  // materializes the file to .metals/out for --patch-module. The editor then
  // fires didChangeWatchedFiles for the new file (workspace/**/*.java glob
  // matches it). This test verifies those events are silently dropped and the
  // materialized file never enters the MBT index or Scala sourcepath.
  test(
    "metals-out-not-indexed-after-jdk-source-hover"
      .tag(TestingServer.virtualDocTag)
  ) {
    cleanWorkspace()
    val mbtJson = // namespaces might filter out the problematic file
      s"""|{
          |}""".stripMargin

    for {
      _ <- initialize(
        s"""|/.metals/mbt.json
            |$mbtJson
            |/src/Foo.scala
            |package example;
            |
            |object Foo {
            |  def show(obj: java.lang.Object): String = {
            |    obj.toString();
            |  }
            |}
            |/src/Dummy.scala
            |package example
            |object Dummy {
            |  def ok: String = ""
            |}
            |""".stripMargin
      )
      _ = assertConnectedToBuildServer("MBT")
      _ <- server.didOpen("src/Foo.scala")
      // Navigate to the definition of toString (a JDK method). In virtual-doc mode
      // this returns a src.zip! URI so the editor can open the JDK source.
      definitions <- server.definitionSubstringQuery(
        "src/Foo.scala",
        "    obj.toStr@@ing();",
      )
      srcZipLoc = definitions.find(_.getUri.contains("src.zip"))
      // Not strictly necessary assertion here, but this is the thing that causes the issue
      _ = assert(
        srcZipLoc.isDefined,
        s"Expected a src.zip! definition for String, got: $definitions",
      )
      // Verify PruneJavaFile actually wrote something to .metals/out.
      metalsOut = workspace.resolve(".metals/out")
      metalsOutFiles = metalsOut.listRecursive.filter(_.isFile).toList
      _ = assert(
        metalsOutFiles.nonEmpty,
        ".metals/out should contain at least one file materialised by PruneJavaFile",
      )
      // Simulate the editor firing didChangeWatchedFiles for each materialised
      // file (workspace/**/*.java glob delivers these events).
      _ <- Future.traverse(metalsOutFiles) { f =>
        server.didChangeWatchedFiles(
          workspace.toNIO.relativize(f.toNIO).toString,
          FileChangeType.Created,
        )
      }
      _ <- Future.traverse(metalsOutFiles) { f =>
        server.didChangeWatchedFiles(
          workspace.toNIO.relativize(f.toNIO).toString
        )
      }
      // Normal workspace features must still work after the spurious events.
      _ = assertNoDiagnostics()
      // crash appeared even after resetting the presentation compiler
      _ <- server.server.resetPresentationCompilers()
      _ <- server.assertHover(
        "src/Foo.scala",
        """|object Foo {
           |  def show(obj: java.lang.Object): String = {
           |    obj.toSt@@ring();
           |  }
           |}""".stripMargin,
        s"""|${"def toString(): String".hover}
            |Returns a string representation of the object.
            |
            |**Returns:** a string representation of the object.""".stripMargin,
      )
      _ <- server.assertHover(
        "src/Dummy.scala",
        """|object Dummy {
           |  def ok: Str@@ing = ""
           |}""".stripMargin,
        s"""|${"type String: String".hover}""".stripMargin,
      )
    } yield ()
  }

  test("mbt-duplicate-source-filenames-in-same-package") {
    cleanWorkspace()
    val mbtJson =
      s"""|{
          |  "namespaces": {
          |    "core": {
          |      "sources": ["main/src/**", "test/src/**"],
          |      "scalaVersion": "${BuildInfo.scalaVersion}"
          |    }
          |  }
          |}""".stripMargin

    val appFile = "main/src/app/App.scala"

    for {
      _ <- initialize(
        s"""|/.metals/mbt.json
            |$mbtJson
            |/main/src/util/Utils.scala
            |package util
            |
            |object MainUtils {
            |  val value: String = "main"
            |}
            |/test/src/util/Utils.scala
            |package util
            |
            |object TestUtils {
            |  val value: String = "test"
            |}
            |/$appFile
            |package app
            |
            |import util.MainUtils
            |import util.TestUtils
            |
            |object App {
            |  def runMain: String = MainUtils.value
            |  def runTest: String = TestUtils.value
            |}
            |""".stripMargin
      )
      _ = assertConnectedToBuildServer("MBT")
      _ <- server.didOpen(appFile)
      _ = assertNoDiagnostics()
      _ <- server.assertHover(
        appFile,
        """|package app
           |
           |import util.MainUtils
           |import util.TestUtils
           |
           |object App {
           |  def runMain: String = MainUtils.val@@ue
           |  def runTest: String = TestUtils.value
           |}""".stripMargin,
        """|```scala
           |val value: String
           |```
           |""".stripMargin.hover,
      )
      _ <- server.assertHover(
        appFile,
        """|package app
           |
           |import util.MainUtils
           |import util.TestUtils
           |
           |object App {
           |  def runMain: String = MainUtils.value
           |  def runTest: String = TestUtils.val@@ue
           |}""".stripMargin,
        """|```scala
           |val value: String
           |```
           |""".stripMargin.hover,
      )
    } yield ()
  }

  test("mbt-uncheckedSources-compiles-with-gitignore-sources") {
    cleanWorkspace()
    val mbtJson =
      s"""|{
          |  "uncheckedSources": ["generated"]
          |}""".stripMargin

    val generatedFile = "generated/core/Generated.scala"

    for {
      _ <- initialize(
        s"""|/.metals/mbt.json
            |$mbtJson
            |/.gitignore
            |generated/
            |/src/core/Main.scala
            |package core
            |
            |object Main {
            |  def main(): Any = GeneratedObject.value
            |}
            |/$generatedFile
            |package core
            |
            |object GeneratedObject {
            |  val value: String = "generated"
            |}
            |""".stripMargin
      )
      _ = assertConnectedToBuildServer("MBT")
      _ = assertNoDiff(
        server.workspaceSymbol("GeneratedObject"),
        "core.GeneratedObject",
      )
      _ <- server.didOpen(generatedFile)
      _ <- server.didOpen("src/core/Main.scala")
      _ <- server.assertHover(
        "src/core/Main.scala",
        """|package core
           |
           |object Main {
           |  def main(): Any = GeneratedObject.val@@ue
           |}""".stripMargin,
        """|```scala
           |val value: String
           |```
           |""".stripMargin.hover,
      )
    } yield ()
  }

  test("mbt-namespace-uncheckedSources-compiles-with-gitignore-sources") {
    cleanWorkspace()
    val mbtJson =
      s"""|{
          |  "namespaces": {
          |    "core": {
          |      "sources": ["src/**"],
          |      "uncheckedSources": ["generated"],
          |      "scalaVersion": "${BuildInfo.scalaVersion}"
          |    }
          |  }
          |}""".stripMargin

    val generatedFile = "generated/core/Generated.scala"

    for {
      _ <- initialize(
        s"""|/.metals/mbt.json
            |$mbtJson
            |/.gitignore
            |generated/
            |/src/core/Main.scala
            |package core
            |
            |object Main {
            |  def main(): Any = GeneratedObject.value
            |}
            |/$generatedFile
            |package core
            |
            |object GeneratedObject {
            |  val value: String = "generated"
            |}
            |""".stripMargin
      )
      _ = assertConnectedToBuildServer("MBT")
      _ = assertNoDiff(
        server.workspaceSymbol("GeneratedObject"),
        "core.GeneratedObject",
      )
      _ <- server.didOpen(generatedFile)
      _ <- server.didOpen("src/core/Main.scala")
      _ <- server.assertHover(
        "src/core/Main.scala",
        """|package core
           |
           |object Main {
           |  def main(): Any = GeneratedObject.val@@ue
           |}""".stripMargin,
        """|```scala
           |val value: String
           |```
           |""".stripMargin.hover,
      )
    } yield ()
  }

  test(
    "mbt-namespace-uncheckedSources-visible-in-dependent-namespace"
  ) {
    cleanWorkspace()
    val mbtJson =
      s"""|{
          |  "namespaces": {
          |    "core": {
          |      "sources": ["src/**"],
          |      "uncheckedSources": ["generated"],
          |      "scalaVersion": "${BuildInfo.scalaVersion}"
          |    },
          |    "extra": {
          |      "sources": ["extra/src/**"],
          |      "scalaVersion": "${BuildInfo.scalaVersion}",
          |      "dependsOn": ["core"]
          |    }
          |  }
          |}""".stripMargin

    val generatedFile = "generated/core/Generated.scala"
    val extraApp = "extra/src/extra/App.scala"

    for {
      _ <- initialize(
        s"""|/.metals/mbt.json
            |$mbtJson
            |/.gitignore
            |generated/
            |/src/core/Base.scala
            |package core
            |
            |object Base {
            |  val label: String = "base"
            |}
            |/$generatedFile
            |package core
            |
            |object GeneratedObject {
            |  val value: String = "generated"
            |}
            |/$extraApp
            |package extra
            |
            |import core.GeneratedObject
            |
            |object App {
            |  def run(): String = GeneratedObject.value
            |}
            |""".stripMargin
      )
      _ = assertConnectedToBuildServer("MBT")
      _ = assertNoDiff(
        server.workspaceSymbol("GeneratedObject"),
        "core.GeneratedObject",
      )
      _ <- server.didOpen(extraApp)
      _ <- server.assertHover(
        extraApp,
        """|package extra
           |
           |import core.GeneratedObject
           |
           |object App {
           |  def run(): String = GeneratedObject.val@@ue
           |}""".stripMargin,
        """|```scala
           |val value: String
           |```
           |""".stripMargin.hover,
      )
    } yield ()
  }

  test("mbt-uncheckedSources-compilers-with-srcjar") {
    cleanWorkspace()
    val srcJarName = "generated-sources.srcjar"
    // Create the srcjar before initialize so it exists when the server first indexes
    val zos = new ZipOutputStream(
      new FileOutputStream(workspace.resolve(srcJarName).toFile)
    )
    zos.putNextEntry(new ZipEntry("core/GeneratedObject.scala"))
    zos.write(
      """|package core
         |
         |object GeneratedObject {
         |  val value: String = "generated"
         |}
         |""".stripMargin.getBytes(StandardCharsets.UTF_8)
    )
    zos.closeEntry()
    zos.close()

    for {
      _ <- initialize(
        s"""|/.metals/mbt.json
            |{
            |  "uncheckedSources": ["$srcJarName"]
            |}
            |/src/core/Main.scala
            |package core
            |
            |object Main {
            |  def main(): Any = GeneratedObject.value
            |}
            |""".stripMargin
      )
      _ = assertConnectedToBuildServer("MBT")
      _ = assertNoDiff(
        server.workspaceSymbol("GeneratedObject"),
        "core.GeneratedObject",
      )
      _ <- server.didOpen("src/core/Main.scala")
      _ <- server.assertHover(
        "src/core/Main.scala",
        """|package core
           |
           |object Main {
           |  def main(): Any = GeneratedObject.val@@ue
           |}""".stripMargin,
        """|```scala
           |val value: String
           |```
           |""".stripMargin.hover,
      )
    } yield ()
  }

  test(
    "mbt-namespace-uncheckedSources-srcjar-visible-in-dependent-namespace"
  ) {
    cleanWorkspace()
    val srcJarName = "generated-sources.srcjar"
    val zos = new ZipOutputStream(
      new FileOutputStream(workspace.resolve(srcJarName).toFile)
    )
    zos.putNextEntry(new ZipEntry("core/GeneratedObject.scala"))
    zos.write(
      """|package core
         |
         |object GeneratedObject {
         |  val value: String = "generated"
         |}
         |""".stripMargin.getBytes(StandardCharsets.UTF_8)
    )
    zos.closeEntry()
    zos.close()

    val extraApp = "extra/src/extra/App.scala"

    for {
      _ <- initialize(
        s"""|/.metals/mbt.json
            |{
            |  "namespaces": {
            |    "core": {
            |      "sources": ["src/**"],
            |      "uncheckedSources": ["$srcJarName"],
            |      "scalaVersion": "${BuildInfo.scalaVersion}"
            |    },
            |    "extra": {
            |      "sources": ["extra/src/**"],
            |      "scalaVersion": "${BuildInfo.scalaVersion}",
            |      "dependsOn": ["core"]
            |    }
            |  }
            |}
            |/src/core/Base.scala
            |package core
            |
            |object Base {
            |  val label: String = "base"
            |}
            |/$extraApp
            |package extra
            |
            |import core.GeneratedObject
            |
            |object App {
            |  def run(): String = GeneratedObject.value
            |}
            |""".stripMargin
      )
      _ = assertConnectedToBuildServer("MBT")
      _ = assertNoDiff(
        server.workspaceSymbol("GeneratedObject"),
        "core.GeneratedObject",
      )
      _ <- server.didOpen(extraApp)
      _ <- server.assertHover(
        extraApp,
        """|package extra
           |
           |import core.GeneratedObject
           |
           |object App {
           |  def run(): String = GeneratedObject.val@@ue
           |}""".stripMargin,
        """|```scala
           |val value: String
           |```
           |""".stripMargin.hover,
      )
    } yield ()
  }

  test("references-with-fallback-compiler-per-scala-binary-version") {
    cleanWorkspace()
    def jarUri(org: String, name: String, version: String): String =
      Fetch
        .create()
        .withDependencies(
          Dependency.of(org, name, version).withTransitive(false)
        )
        .fetch()
        .asScala
        .map(_.toPath.toUri.toString)
        .head
    val scala2Binary =
      V.scala213.split("\\.").take(2).mkString(".")
    val xmlId = s"org.scala-lang.modules:scala-xml_$scala2Binary:2.3.0"
    val sourcecodeId = "com.lihaoyi:sourcecode_3:0.4.2"
    // Each namespace has a dependency that is only on its own classpath. The
    // fallback compiler is Scala 2.13 here and only gets the scala-xml jar, so
    // the Scala 3 sources need their own fallback compiler, otherwise
    // `MoreValues.scala` is indexed without `sourcecode` and its reference is
    // missed.
    val mbtJson =
      s"""|{
          |  "dependencyModules": [
          |    {
          |      "id": "$xmlId",
          |      "jar": "${jarUri("org.scala-lang.modules", s"scala-xml_$scala2Binary", "2.3.0")}"
          |    },
          |    {
          |      "id": "$sourcecodeId",
          |      "jar": "${jarUri("com.lihaoyi", "sourcecode_3", "0.4.2")}"
          |    }
          |  ],
          |  "namespaces": {
          |    "scala2": {
          |      "sources": ["scala2/**"],
          |      "scalaVersion": "${V.scala213}",
          |      "dependencyModules": ["$xmlId"]
          |    },
          |    "scala3": {
          |      "sources": ["scala3/**"],
          |      "scalaVersion": "${V.scala3}",
          |      "dependencyModules": ["$sourcecodeId"]
          |    }
          |  }
          |}""".stripMargin
    val scala2File = "scala2/Nodes.scala"
    val scala3File = "scala3/Values.scala"
    val scala3Usage = "scala3/MoreValues.scala"

    for {
      _ <- initialize(
        s"""|/.metals/mbt.json
            |$mbtJson
            |/$scala2File
            |package a
            |
            |abstract class Nodes extends scala.xml.NodeSeq
            |/$scala3File
            |package b
            |
            |abstract class Values extends sourcecode.SourceValue[Int]
            |/$scala3Usage
            |package b
            |
            |abstract class MoreValues extends sourcecode.SourceValue[String]
            |""".stripMargin
      )
      _ = assertConnectedToBuildServer("MBT")
      _ <- server.didOpenAndFocus(scala3File)
      _ <- server.assertReferencesSubquery(
        scala3File,
        "sourcecode.Source@@Value",
        """|scala3/MoreValues.scala:3:46: reference
           |abstract class MoreValues extends sourcecode.SourceValue[String]
           |                                             ^^^^^^^^^^^
           |scala3/Values.scala:3:42: reference
           |abstract class Values extends sourcecode.SourceValue[Int]
           |                                         ^^^^^^^^^^^
           |""".stripMargin,
      )
    } yield ()
  }
}

class MbtTargetClasspathLspSuite
    extends BaseCompletionLspSuite("mbt-target-classpath") {

  override def userConfig: UserConfiguration =
    super.userConfig.copy(
      fallbackScalaVersion = Some(BuildInfo.scalaVersion),
      presentationCompilerDiagnostics = true,
      buildOnChange = false,
      buildOnFocus = false,
      workspaceSymbolProvider = WorkspaceSymbolProviderConfig.MBT,
      referenceProvider = ReferenceProviderConfig.MBT,
      fallbackClasspath = FallbackClasspathConfig.None,
      fallbackSourcepath = FallbackSourcepathConfig.AllSources,
      preferredBuildServer = Some(MbtBuildServer.name),
      autoImportBuilds = AutoImportBuildKind.All,
    )

  override def initializeGitRepo: Boolean = true

  test("target-classpath-before-protobuf-outline") {
    cleanWorkspace()
    val jar = workspace.resolve("dependency.jar")
    val result = TurbineCompiler.compileClassfiles(
      ParArray(
        """|package generated.example;
           |
           |public final class Dependency {
           |  public static Builder newBuilder() { return new Builder(); }
           |
           |  public static final class Builder {
           |    public Builder project() { return this; }
           |  }
           |}
           |""".stripMargin
      ),
      (text: String) => Seq(new SourceFile("Dependency.java", text)),
      Nil,
      EmptyWorkDoneProgress,
    )(using server.reports)
    val output = new ZipOutputStream(Files.newOutputStream(jar.toNIO))
    try {
      for ((name, bytes) <- result.lowered.bytes().asScala) {
        output.putNextEntry(new ZipEntry(s"$name.class"))
        output.write(bytes)
        output.closeEntry()
      }
    } finally output.close()

    val mbtJson = new MbtJsonBuilder(
      BuildInfo.scalaVersion,
      dependencyModules = List(
        MbtDependencyModule(
          "com.example:dependency:1.0.0",
          jar.toURI.toString,
          null,
        )
      ),
    ).addNamespace("main", List("src/**")).build()
    val source = "src/Main.java"

    for {
      _ <- initialize(
        s"""|/.metals/mbt.json
            |$mbtJson
            |/src/dependency.proto
            |syntax = "proto3";
            |package example;
            |option java_package = "generated.example";
            |option java_multiple_files = true;
            |message Dependency {}
            |/$source
            |package example;
            |
            |import generated.example.Dependency;
            |
            |public class Main {
            |  public void test() {
            |    Dependency.newBuilder().project();
            |  }
            |}
            |""".stripMargin
      )
      _ <- server.didOpen(source)
      _ <- server.didFocus(source)
      _ = assertNoDiagnostics()
    } yield ()
  }
}
