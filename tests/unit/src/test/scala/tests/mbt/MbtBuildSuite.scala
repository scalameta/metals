package tests.mbt

import java.nio.file.Files
import java.nio.file.Paths

import scala.meta.internal.metals.BuildInfo
import scala.meta.internal.metals.JsonParser.toJsonObject
import scala.meta.internal.metals.MetalsEnrichments.*
import scala.meta.internal.metals.ScalaVersionSelector
import scala.meta.internal.metals.mbt.MbtBuild
import scala.meta.internal.metals.mbt.MbtBuildServer
import scala.meta.io.AbsolutePath

import ch.epfl.scala.bsp4j.ScalaMainClassesParams
import ch.epfl.scala.bsp4j.SourceItemKind
import ch.epfl.scala.bsp4j.SourcesParams
import com.google.gson.GsonBuilder
import tests.FileLayout

class MbtBuildSuite extends tests.BaseSuite {

  test("legacy-flat-format") {
    val dir = Files.createTempDirectory("mbt-legacy")
    val f = dir.resolve("mbt.json")
    val jarUri = Paths.get("/tmp/scala-library.jar").toUri.toString
    val initialContent =
      s"""{
         |  "dependencyModules": [
         |    {
         |      "id": "org.scala-lang:scala-library:2.13.16",
         |      "jar": "$jarUri"
         |    }
         |  ]
         |}""".stripMargin
    Files.writeString(
      f,
      initialContent,
    )
    val build = MbtBuild.fromFile(f)

    val prettyGson = new GsonBuilder().setPrettyPrinting().create()
    assertNoDiff(prettyGson.toJson(build.toJsonObject), initialContent)

    assert(!build.isEmpty)
    assertEquals(build.getNamespaces.size(), 0)

    val asBsp = build.asBspModules
    assertEquals(asBsp.getItems().size(), 1)
    assertEquals(
      asBsp.getItems().get(0).getTarget().getUri(),
      MbtBuild.LegacyTargetName,
    )
  }

  test("namespaces-format") {
    val dir = Files.createTempDirectory("mbt-ns")
    val f = dir.resolve("mbt.json")
    val jarUri = Paths.get("/tmp/scala-library.jar").toUri.toString
    val initialContent =
      s"""|{
          |  "dependencyModules": [
          |    {
          |      "id": "org.scala-lang:scala-library:2.13.16",
          |      "jar": "$jarUri"
          |    }
          |  ],
          |  "namespaces": {
          |    "core": {
          |      "sources": [
          |        "./src"
          |      ],
          |      "scalacOptions": [
          |        "-release",
          |        "11"
          |      ],
          |      "javacOptions": [
          |        "--release",
          |        "11"
          |      ],
          |      "dependencyModules": [
          |        "org.scala-lang:scala-library:2.13.16"
          |      ]
          |    },
          |    "extra": {
          |      "sources": [
          |        "./src/**"
          |      ],
          |      "dependencyModules": [
          |        "org.scala-lang:scala-library:2.13.16"
          |      ],
          |      "dependsOn": [
          |        "core"
          |      ]
          |    }
          |  }
          |}
          |""".stripMargin
    Files.writeString(
      f,
      initialContent,
    )
    val build = MbtBuild.fromFile(f)

    val prettyGson = new GsonBuilder().setPrettyPrinting().create()
    assertNoDiff(prettyGson.toJson(build.toJsonObject), initialContent)

    assert(!build.isEmpty)
    assertEquals(build.getNamespaces.size(), 2)

    val targets = build.mbtTargets.map(
      _.buildTarget(AbsolutePath(dir), ScalaVersionSelector.default)
    )
    assertEquals(
      targets
        .map(_.getId().getUri().toString)
        .toSet,
      Set("mbt://namespace/core", "mbt://namespace/extra"),
    )
    val extraTarget = targets
      .find(_.getDisplayName == "extra")
      .getOrElse(fail("missing extra target"))
    assertEquals(
      extraTarget.getDependencies.asScala.map(_.getUri).toSeq.sorted,
      Seq("mbt://namespace/core"),
    )
  }

  test("namespaces-share-dependency-module-data") {
    val dir = Files.createTempDirectory("mbt-shared-modules")
    val f = dir.resolve("mbt.json")
    val jarUri = Paths.get("/tmp/example.jar").toUri.toString
    val sourcesUri = Paths.get("/tmp/example-sources.jar").toUri.toString
    val id = "com.example:example:1.0.0"
    Files.writeString(
      f,
      s"""|{
          |  "dependencyModules": [
          |    { "id": "$id", "jar": "$jarUri", "sources": "$sourcesUri" }
          |  ],
          |  "namespaces": {
          |    "a": { "sources": ["a"], "dependencyModules": ["$id"] },
          |    "b": { "sources": ["b"], "dependencyModules": ["$id", "unknown"] },
          |    "c": { "sources": ["c"] }
          |  }
          |}
          |""".stripMargin,
    )
    val workspace = AbsolutePath(dir)
    val build = MbtBuild.fromFile(f)

    val module = build.getDependencyModules().get(0)
    val idsA = build.getNamespaces.get("a").getDependencyModuleIds
    val idsB = build.getNamespaces.get("b").getDependencyModuleIds
    assertEquals(idsB.asScala.toList, List(id, "unknown"))
    assert(idsA.get(0) eq module.id)
    assert(idsB.get(0) eq module.id)

    val targets = build.mbtTargets
    val a = targets.find(_.name == "a").getOrElse(fail("missing a"))
    val b = targets.find(_.name == "b").getOrElse(fail("missing b"))

    val classpathA = a.scalacOptionsItem(workspace).getClasspath
    val classpathB = b.javacOptionsItem(workspace).getClasspath
    assertEquals(classpathA.asScala.toList, List(jarUri))
    assert(classpathA eq a.javacOptionsItem(workspace).getClasspath)
    assert(classpathA.get(0) eq classpathB.get(0))

    val sourcesA = a.dependencySourcesItem.getSources
    assertEquals(sourcesA.asScala.toList, List(sourcesUri))
    assert(sourcesA eq a.dependencySourcesItem.getSources)
    assert(sourcesA.get(0) eq b.dependencySourcesItem.getSources.get(0))

    val modulesA = a.dependencyModulesItem.getModules
    assertEquals(modulesA.asScala.map(_.getName).toList, List(id))
    assert(modulesA eq a.dependencyModulesItem.getModules)
    assert(modulesA.get(0) eq b.dependencyModulesItem.getModules.get(0))
  }

  test("namespaces-preserve-compiler-options-and-java-home") {
    val dir = Files.createTempDirectory("mbt-options")
    val f = dir.resolve("mbt.json")
    val jarUri = Paths.get("/tmp/example.jar").toUri.toString
    val javaHome = Paths.get("/tmp/jdk-25").toString.replace("\\", "\\\\")
    Files.writeString(
      f,
      s"""|{
          |  "dependencyModules": [
          |    {
          |      "id": "com.example:example:1.0.0",
          |      "jar": "$jarUri"
          |    }
          |  ],
          |  "namespaces": {
          |    "app": {
          |      "sources": [
          |        "src/main/java"
          |      ],
          |      "scalacOptions": [
          |        "-deprecation",
          |        "-Xlint"
          |      ],
          |      "javacOptions": [
          |        "--release",
          |        "25",
          |        "-parameters"
          |      ],
          |      "dependencyModules": [
          |        "com.example:example:1.0.0"
          |      ],
          |      "scalaVersion": "${BuildInfo.scala213}",
          |      "javaHome": "$javaHome"
          |    }
          |  }
          |}
          |""".stripMargin,
    )

    val workspace = AbsolutePath(dir)
    val target = MbtBuild
      .fromFile(f)
      .mbtTargets
      .find(_.name == "app")
      .getOrElse(fail("missing app target"))

    assertEquals(target.scalacOptions, Seq("-deprecation", "-Xlint"))
    assertEquals(target.javacOptions, Seq("--release", "25", "-parameters"))
    assertEquals(target.javaHome, Some(Paths.get("/tmp/jdk-25").toString))
    assertEquals(
      target.scalacOptionsItem(workspace).getClasspath.asScala.toList,
      List(jarUri),
    )
    assertEquals(
      target.javacOptionsItem(workspace).getOptions.asScala.toList,
      List("--release", "25", "-parameters"),
    )
  }

  test("glob-inverse-sources") {
    val dir = Files.createTempDirectory("mbt-glob")
    val ws = AbsolutePath(dir)
    val scalaPath = ws.resolve("src/main/scala/a/B.scala")
    val javaPath = ws.resolve("src/main/scala/a/C.java")
    Files.createDirectories(scalaPath.parent.toNIO)
    Files.createFile(scalaPath.toNIO)
    Files.createFile(javaPath.toNIO)

    val f = dir.resolve("mbt.json")
    Files.writeString(
      f,
      """|{
         |  "namespaces": {
         |    "app": {
         |      "sources": ["./src/**/*.scala"]
         |    }
         |  }
         |}
         |""".stripMargin,
    )
    val build = MbtBuild.fromFile(f)
    assertEquals(
      build.mbtTargets
        .filter(_.containsSource(ws, scalaPath))
        .map(_.id)
        .map(_.getUri)
        .toSeq,
      Seq("mbt://namespace/app"),
    )
    assertEquals(
      build.mbtTargets.filter(_.containsSource(ws, javaPath)).length,
      0,
    )
    val sourceItems = build.mbtTargets.map(_.sourcesItem(ws))
    val appSources = sourceItems
      .find(_.getTarget.getUri == "mbt://namespace/app")
      .map(_.getSources.asScala.toSeq)
      .getOrElse(fail("missing app sources"))
    assertEquals(appSources.size, 0)
  }

  test("glob-prefixes-prune-directory-scan") {
    val workspace = AbsolutePath(Files.createTempDirectory("prefixing-globs"))
    FileLayout.fromString(
      s"""|/.metals/mbt.json
          |{
          |  "namespaces": {
          |    "core": {
          |      "sources": ["core/src/**"],
          |      "scalaVersion": "${BuildInfo.scala213}"
          |    },
          |    "shared": {
          |      "sources": ["**/shared/**"],
          |      "scalaVersion": "${BuildInfo.scala213}"
          |    }
          |  }
          |}
          |""".stripMargin,
      root = workspace,
    )

    val targets = MbtBuild.fromWorkspace(workspace).mbtTargets
    val core = targets.find(_.name == "core").get
    val shared = targets.find(_.name == "shared").get

    assertEquals(
      core.globMatchers.head.prefix.map(_.toString.replace('\\', '/')),
      Some("core/src"),
    )
    assert(core.shouldScanGlobDirectory(Paths.get("")))
    assert(core.shouldScanGlobDirectory(Paths.get("core")))
    assert(core.shouldScanGlobDirectory(Paths.get("core/src")))
    assert(!core.shouldScanGlobDirectory(Paths.get("extra")))

    assertEquals(shared.globMatchers.head.prefix, None)
    assert(shared.shouldScanGlobDirectory(Paths.get("anywhere")))
  }

  test("build-target-sources-expands-globs") {
    val workspace = AbsolutePath(Files.createTempDirectory("prefixing-globs"))
    FileLayout.fromString(
      s"""|/.metals/mbt.json
          |{
          |  "namespaces": {
          |    "core": {
          |      "sources": ["core/src/**"],
          |      "scalaVersion": "${BuildInfo.scala213}"
          |    }
          |  }
          |}
          |/core/src/core/Model.scala
          |package core
          |
          |object Model
          |/core/src/core/Service.scala
          |package core
          |
          |object Service
          |/core/src/core/Helper.java
          |package core;
          |
          |class Helper {}
          |/core/src/core/ignored.conf
          |value = 1
          |""".stripMargin,
      root = workspace,
    )

    val build = MbtBuild.fromWorkspace(workspace)
    val server =
      new MbtBuildServer(
        workspace,
        () => build,
        ScalaVersionSelector.default,
        debugStarter = None,
      )(using scala.concurrent.ExecutionContext.global)
    val targets = build.mbtTargets
    val result =
      server
        .buildTargetSources(new SourcesParams(targets.map(_.id).asJava))
        .get()
    val coreTarget = targets.find(_.name == "core").get
    val sourceItems =
      result.getItems.asScala.find(_.getTarget == coreTarget.id).get
    val sourcesByUri =
      sourceItems.getSources.asScala.map(item => item.getUri -> item).toMap

    val model = workspace.resolve("core/src/core/Model.scala").toURI.toString
    val service =
      workspace.resolve("core/src/core/Service.scala").toURI.toString
    val helper = workspace.resolve("core/src/core/Helper.java").toURI.toString
    val ignored =
      workspace.resolve("core/src/core/ignored.conf").toURI.toString

    assert(sourcesByUri.contains(model))
    assert(sourcesByUri.contains(service))
    assert(sourcesByUri.contains(helper))
    assert(!sourcesByUri.contains(ignored))
    assertEquals(sourcesByUri(model).getKind, SourceItemKind.FILE)
    assertEquals(sourcesByUri(service).getKind, SourceItemKind.FILE)
    assertEquals(sourcesByUri(helper).getKind, SourceItemKind.FILE)
  }

  test("namespaces-preserve-test-classes") {
    val dir = Files.createTempDirectory("mbt-test-classes")
    val f = dir.resolve("mbt.json")
    Files.writeString(
      f,
      """|{
         |  "namespaces": {
         |    "//test": {
         |      "sources": [
         |        "test/FooTest.java",
         |        "test/BarTest.java"
         |      ],
         |      "configurations": [
         |        "//test:BarTest",
         |        "//test:FooTest"
         |      ],
         |      "testClasses": [
         |        {
         |          "className": "test.BarTest",
         |          "configuration": "//test:BarTest",
         |          "framework": "JUnit"
         |        },
         |        {
         |          "className": "test.FooTest",
         |          "configuration": "//test:FooTest",
         |          "framework": "JUnit"
         |        }
         |      ]
         |    }
         |  }
         |}
         |""".stripMargin,
    )
    val target = MbtBuild
      .fromFile(f)
      .mbtTargets
      .find(_.name == "//test")
      .getOrElse(fail("missing //test target"))

    assertEquals(
      target.testClasses.map(tc =>
        (tc.className, tc.configuration, tc.framework)
      ),
      Seq(
        ("test.BarTest", "//test:BarTest", "JUnit"),
        ("test.FooTest", "//test:FooTest", "JUnit"),
      ),
    )
  }

  test("namespaces-preserve-main-classes") {
    val dir = Files.createTempDirectory("mbt-main-classes")
    val f = dir.resolve("mbt.json")
    Files.writeString(
      f,
      """|{
         |  "namespaces": {
         |    "//app": {
         |      "sources": [
         |        "app/Main.scala",
         |        "app/Other.scala"
         |      ],
         |      "configurations": [
         |        "//app:hello",
         |        "//app:other"
         |      ],
         |      "mainClasses": [
         |        {
         |          "className": "app.Main",
         |          "configuration": "//app:hello"
         |        },
         |        {
         |          "className": "app.Other",
         |          "configuration": "//app:other"
         |        }
         |      ]
         |    }
         |  }
         |}
         |""".stripMargin,
    )
    val build = MbtBuild.fromFile(f)
    val target = build.mbtTargets
      .find(_.name == "//app")
      .getOrElse(fail("missing //app target"))

    assertEquals(
      target.mainClasses.map(mc => (mc.className, mc.configuration)),
      Seq(
        ("app.Main", "//app:hello"),
        ("app.Other", "//app:other"),
      ),
    )

    val server =
      new MbtBuildServer(
        AbsolutePath(dir),
        () => build,
        ScalaVersionSelector.default,
        debugStarter = None,
      )(using scala.concurrent.ExecutionContext.global)
    val classNames = server
      .buildTargetScalaMainClasses(
        new ScalaMainClassesParams(List(target.id).asJava)
      )
      .get()
      .getItems
      .asScala
      .flatMap(_.getClasses.asScala.map(_.getClassName))
    assertEquals(classNames.toSeq, Seq("app.Main", "app.Other"))
  }

}
