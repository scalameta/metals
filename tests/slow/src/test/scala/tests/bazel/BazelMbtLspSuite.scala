package tests.bazel

import scala.concurrent.duration.*

import scala.meta.internal.builds.ShellRunner
import scala.meta.internal.metals.BuildInfo as V
import scala.meta.internal.metals.InitializationOptions
import scala.meta.internal.metals.Messages
import scala.meta.internal.metals.MetalsEnrichments.*
import scala.meta.internal.metals.config.AutoImportBuildKind
import scala.meta.internal.metals.config.JavaSymbolLoaderConfig
import scala.meta.internal.metals.config.ReferenceProviderConfig
import scala.meta.internal.metals.config.UserConfiguration
import scala.meta.internal.metals.config.WorkspaceSymbolProviderConfig
import scala.meta.internal.metals.mbt.MbtBuildServer
import scala.meta.io.AbsolutePath

import tests.BaseBazelServerSuite
import tests.BaseLspSuite
import tests.BaseMbtSuite
import tests.BazelBuildLayout
import tests.MbtTestInitializer
import tests.ScriptsAssertions
import tests.TestHovers
import tests.TestingServer

/**
 * End-to-end: Bazel workspace → MBT import (`bazel query` + `.metals/mbt.json`)
 * → [[MbtBuildServer]] → Scala hover.
 */
class BazelMbtLspSuite
    extends BaseLspSuite("bazel-mbt", MbtTestInitializer)
    with TestHovers
    with ScriptsAssertions
    with BaseMbtSuite
    with BaseBazelServerSuite {

  private val bazelVersion = "8.2.1"

  override protected def initializationOptions: Option[InitializationOptions] =
    Some(TestingServer.TestDefault.copy(testExplorerProvider = Some(true)))

  override def userConfig: UserConfiguration =
    super.userConfig.copy(
      fallbackScalaVersion = Some(
        "2.13.12"
      ), // This should not be used if the target has a scala version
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

  private val catsVersion = "2.13.0"
  private val jsoupVersion = "1.21.1"

  /** Same targets as [[BazelLspSuite]], plus a project view so MBT import scopes `bazel query`. */
  private def bazelWorkspaceLayout: String = {
    val projectView =
      """/.bazelproject
        |targets:
        |    //...
        |
        |""".stripMargin
    val rulesAndSources1 = rulesAndSources("maven")
    val rulesAndSources2 =
      s"""|
          |/app/BUILD
          |load("@rules_scala//scala:scala.bzl", "scala_binary")
          |
          |scala_binary(
          |    name = "hello",
          |    srcs = ["Main.scala", "Decode.scala"],
          |    main_class = "main",
          |    deps = ["//core:hello_lib"],
          |)
          |
          |/app/Main.scala
          |import core.Hello
          |
          |object Main {
          |  def msg = new Hello().hello
          |}
          |
          |/app/Decode.scala
          |package app
          |
          |class Decode {
          | def decoded = this
          |}
          |
          |object Decode {
          | def decode: String = "decode"
          |}
          |""".stripMargin
    projectView + rulesAndSources1 + rulesAndSources2
  }

  private val mavenDeps: List[String] = List(
    s"org.typelevel:cats-core_2.13:$catsVersion"
  )

  private val singleCoreMbtJson: String =
    """|{
       |  "dependencyModules": [
       |    {
       |      "id": "org.scala-lang:scala-library:2.13.16",
       |      "jar": "<jar-path>",
       |      "sources": "<sources-path>"
       |    },
       |    {
       |      "id": "org.typelevel:cats-core_2.13:2.13.0",
       |      "jar": "<jar-path>",
       |      "sources": "<sources-path>"
       |    },
       |    {
       |      "id": "org.typelevel:cats-kernel_2.13:2.13.0",
       |      "jar": "<jar-path>",
       |      "sources": "<sources-path>"
       |    }
       |  ],
       |  "namespaces": {
       |    "//core": {
       |      "sources": [
       |        "core/Bar.scala",
       |        "core/Hello.scala"
       |      ],
       |      "scalacOptions": [
       |        "-deprecation"
       |      ],
       |      "javacOptions": [],
       |      "dependencyModules": [
       |        "org.scala-lang:scala-library:2.13.16",
       |        "org.typelevel:cats-core_2.13:2.13.0",
       |        "org.typelevel:cats-kernel_2.13:2.13.0"
       |      ],
       |      "scalaVersion": "2.13.18",
       |      "dependsOn": [],
       |      "classDirectories": []
       |    }
       |  },
       |  "uncheckedSources": []
       |}""".stripMargin

  private val javaMavenDeps: List[String] = List(
    s"org.jsoup:jsoup:$jsoupVersion"
  )

  private def javaBazelWorkspaceLayout: String =
    """|/.bazelproject
       |targets:
       |    //...
       |
       |/lib/BUILD
       |java_library(
       |    name = "parser",
       |    srcs = ["Parser.java"],
       |    visibility = ["//visibility:public"],
       |    javacopts = ["-Xlint:unchecked"],
       |    deps = ["@maven//:org_jsoup_jsoup"],
       |)
       |
       |/lib/Parser.java
       |package lib;
       |
       |import org.jsoup.Jsoup;
       |import org.jsoup.nodes.Document;
       |
       |public class Parser {
       |  public String title(String html) {
       |    Document document = Jsoup.parse(html);
       |    return document.title();
       |  }
       |}
       |
       |/app/BUILD
       |java_binary(
       |    name = "main",
       |    srcs = ["Main.java"],
       |    main_class = "app.Main",
       |    deps = ["//lib:parser"],
       |)
       |
       |/app/Main.java
       |package app;
       |
       |import lib.Parser;
       |
       |public class Main {
       |  public static void main(String[] args) {
       |    String title = new Parser().title("<html><head><title>Hello</title></head></html>");
       |    System.out.println(title);
       |  }
       |}
       |""".stripMargin

  private def filegroupBazelWorkspaceLayout: String =
    """|/.bazelproject
       |targets:
       |    //...
       |
       |/lib/BUILD
       |load("@rules_scala//scala:scala.bzl", "scala_library")
       |
       |filegroup(
       |    name = "library_sources",
       |    srcs = [
       |        "Library.scala",
       |        "More.scala",
       |    ],
       |)
       |
       |scala_library(
       |    name = "library",
       |    srcs = [":library_sources"],
       |)
       |
       |/lib/Library.scala
       |package lib
       |
       |class Library {
       |  def message: String = "hello"
       |}
       |
       |/lib/More.scala
       |package lib
       |
       |class More {
       |  def library = new Library().message
       |}
       |""".stripMargin

  private def pinMaven(workspace: AbsolutePath): Unit =
    pinHub("maven")(workspace)

  private def pinHub(hubName: String)(workspace: AbsolutePath): Unit = {
    workspace.resolve("maven_install.json").touch()
    ShellRunner.runSync(
      List("bazel", "run", s"@$hubName//:pin"),
      workspace,
      redirectErrorOutput = false,
      timeout = 1.minute,
    )
  }

  private def rulesAndSources(hubName: String) =
    s"""|/core/BUILD
        |load("@rules_scala//scala:scala.bzl", "scala_library")
        |
        |scala_library(
        |    name = "hello_lib",
        |    srcs = ["Hello.scala", "Bar.scala"],
        |    visibility = ["//visibility:public"],
        |    scalacopts = ["-deprecation"],
        |    deps = ["@$hubName//:org_typelevel_cats_core_2_13"],
        |)
        |
        |/core/Hello.scala
        |package core
        |
        |import cats.syntax.all._
        |
        |class Hello {
        |  def hello: String = "Hello"
        |  def catOption: Option[Int] = 1.some
        |
        |}
        |
        |/core/Bar.scala
        |package core
        |
        |class Bar {
        |  def bar: String = "bar"
        |  def hi = new Hello().hello
        |}
        |""".stripMargin

  private def customHubWorkspaceLayout(hubName: String): String = {
    val projectView =
      """|/.bazelproject
         |targets:
         |    //core/...
         |
         |""".stripMargin

    projectView + rulesAndSources(hubName)
  }

  private val skewHubA = "cats_a"
  private val skewHubB = "cats_b"
  private val skewVersionA = "2.12.0"
  private val skewVersionB = "2.13.0"

  private def multiHubWorkspaceLayout: String = {
    val projectView =
      """|/.bazelproject
         |targets:
         |    //...
         |
         |""".stripMargin
    val coreA =
      s"""|/core_a/BUILD
          |load("@rules_scala//scala:scala.bzl", "scala_library")
          |
          |scala_library(
          |    name = "cats_a",
          |    srcs = ["A.scala"],
          |    deps = ["@$skewHubA//:org_typelevel_cats_core_2_13"],
          |)
          |
          |/core_a/A.scala
          |package a
          |
          |import cats.syntax.all._
          |
          |class A {
          |  def value: Option[Int] = 1.some
          |}
          |""".stripMargin
    val coreB =
      s"""|/core_b/BUILD
          |load("@rules_scala//scala:scala.bzl", "scala_library")
          |
          |scala_library(
          |    name = "cats_b",
          |    srcs = ["B.scala"],
          |    deps = ["@$skewHubB//:org_typelevel_cats_core_2_13"],
          |)
          |
          |/core_b/B.scala
          |package b
          |
          |import cats.syntax.all._
          |
          |class B {
          |  def value: Option[Int] = 2.some
          |}
          |""".stripMargin
    projectView + coreA + coreB
  }

  private def mixedScalaVersionsLayout: String =
    s"""|/.bazelproject
        |targets:
        |    //...
        |
        |/MODULE.bazel
        |bazel_dep(name = "rules_scala", version = "7.2.4")
        |
        |scala_config = use_extension("@rules_scala//scala/extensions:config.bzl", "scala_config")
        |scala_config.settings(
        |    scala_version = "${V.scala213}",
        |    scala_versions = ["${V.scala213}", "${V.scala3}"],
        |)
        |
        |scala_deps = use_extension("@rules_scala//scala/extensions:deps.bzl", "scala_deps")
        |scala_deps.settings(fetch_sources = True)
        |scala_deps.scala()
        |use_repo(scala_deps, "rules_scala_toolchains")
        |
        |register_toolchains("@rules_scala_toolchains//...:all")
        |
        |/lib2/BUILD
        |load("@rules_scala//scala:scala.bzl", "scala_library")
        |
        |scala_library(
        |    name = "lib2",
        |    srcs = ["Lib2.scala"],
        |)
        |
        |/lib2/Lib2.scala
        |package lib2
        |
        |class Lib2
        |
        |/lib3/BUILD
        |load("@rules_scala//scala:scala.bzl", "scala_library")
        |
        |scala_library(
        |    name = "lib3",
        |    srcs = ["Lib3.scala"],
        |    scala_version = "${V.scala3}",
        |)
        |
        |/lib3/Lib3.scala
        |package lib3
        |
        |class Lib3
        |""".stripMargin

  private def pinHubs(hubNames: List[String])(workspace: AbsolutePath): Unit = {
    for (hubName <- hubNames)
      workspace.resolve(s"${hubName}_install.json").touch()
    // Pinning two hubs fetches two sets of Maven artifacts, so allow more time
    // than the single-hub `pinHub`.
    for (hubName <- hubNames)
      ShellRunner.runSync(
        List("bazel", "run", s"@$hubName//:pin"),
        workspace,
        redirectErrorOutput = false,
        timeout = 3.minutes,
      )
  }

  test("bazel-import-mbt-multi-hub-version-skew") {
    client.selectedServer = Messages.ChooseBuildServer.mbt
    cleanWorkspace()
    for {
      _ <- initialize(
        BazelBuildLayout.multiHub(
          multiHubWorkspaceLayout,
          V.scala213,
          bazelVersion,
          List(
            skewHubA -> List(s"org.typelevel:cats-core_2.13:$skewVersionA"),
            skewHubB -> List(s"org.typelevel:cats-core_2.13:$skewVersionB"),
          ),
        ),
        runAdditionalCommands = pinHubs(List(skewHubA, skewHubB)),
      )
      _ <- server.headServer.connectionProvider.buildServerPromise.future
      mbtFile = workspace.resolve(".metals/mbt.json").readText
      // Each namespace references the cats (and transitively cats-kernel /
      // scala-library) version from its own hub: //core_a -> 2.12.0, //core_b ->
      // 2.13.0, even though both hubs share the coordinate
      // `org_typelevel_cats_core_2_13`.
      _ = assertNoDiff(
        escapeMbtFile(mbtFile),
        s"""|{
            |  "dependencyModules": [
            |    {
            |      "id": "org.scala-lang:scala-library:2.13.14",
            |      "jar": "<jar-path>",
            |      "sources": "<sources-path>"
            |    },
            |    {
            |      "id": "org.scala-lang:scala-library:2.13.16",
            |      "jar": "<jar-path>",
            |      "sources": "<sources-path>"
            |    },
            |    {
            |      "id": "org.typelevel:cats-core_2.13:2.12.0",
            |      "jar": "<jar-path>",
            |      "sources": "<sources-path>"
            |    },
            |    {
            |      "id": "org.typelevel:cats-core_2.13:2.13.0",
            |      "jar": "<jar-path>",
            |      "sources": "<sources-path>"
            |    },
            |    {
            |      "id": "org.typelevel:cats-kernel_2.13:2.12.0",
            |      "jar": "<jar-path>",
            |      "sources": "<sources-path>"
            |    },
            |    {
            |      "id": "org.typelevel:cats-kernel_2.13:2.13.0",
            |      "jar": "<jar-path>",
            |      "sources": "<sources-path>"
            |    }
            |  ],
            |  "namespaces": {
            |    "//core_a": {
            |      "sources": [
            |        "core_a/A.scala"
            |      ],
            |      "scalacOptions": [],
            |      "javacOptions": [],
            |      "dependencyModules": [
            |        "org.scala-lang:scala-library:2.13.14",
            |        "org.typelevel:cats-core_2.13:2.12.0",
            |        "org.typelevel:cats-kernel_2.13:2.12.0"
            |      ],
            |      "scalaVersion": "2.13.18",
            |      "dependsOn": [],
            |      "classDirectories": []
            |    },
            |    "//core_b": {
            |      "sources": [
            |        "core_b/B.scala"
            |      ],
            |      "scalacOptions": [],
            |      "javacOptions": [],
            |      "dependencyModules": [
            |        "org.scala-lang:scala-library:2.13.16",
            |        "org.typelevel:cats-core_2.13:2.13.0",
            |        "org.typelevel:cats-kernel_2.13:2.13.0"
            |      ],
            |      "scalaVersion": "2.13.18",
            |      "dependsOn": [],
            |      "classDirectories": []
            |    }
            |  },
            |  "uncheckedSources": []
            |}""".stripMargin,
      )
    } yield ()
  }

  test("bazel-import-mbt-server-hover") {
    client.selectedServer = Messages.ChooseBuildServer.mbt
    cleanWorkspace()
    for {
      _ <- initialize(
        BazelBuildLayout(
          bazelWorkspaceLayout,
          V.scala213,
          bazelVersion,
          mavenDeps,
        ),
        runAdditionalCommands = pinMaven,
      )
      _ <- server.headServer.connectionProvider.buildServerPromise.future
      mbtFile = workspace.resolve(".metals/mbt.json").readText
      _ = assertNoDiff(
        escapeMbtFile(mbtFile),
        s"""|{
            |  "dependencyModules": [
            |    {
            |      "id": "org.scala-lang:scala-library:2.13.16",
            |      "jar": "<jar-path>",
            |      "sources": "<sources-path>"
            |    },
            |    {
            |      "id": "org.typelevel:cats-core_2.13:2.13.0",
            |      "jar": "<jar-path>",
            |      "sources": "<sources-path>"
            |    },
            |    {
            |      "id": "org.typelevel:cats-kernel_2.13:2.13.0",
            |      "jar": "<jar-path>",
            |      "sources": "<sources-path>"
            |    }
            |  ],
            |  "namespaces": {
            |    "//core": {
            |      "sources": [
            |        "core/Bar.scala",
            |        "core/Hello.scala"
            |      ],
            |      "scalacOptions": [
            |        "-deprecation"
            |      ],
            |      "javacOptions": [],
            |      "dependencyModules": [
            |        "org.scala-lang:scala-library:2.13.16",
            |        "org.typelevel:cats-core_2.13:2.13.0",
            |        "org.typelevel:cats-kernel_2.13:2.13.0"
            |      ],
            |      "scalaVersion": "2.13.18",
            |      "dependsOn": [],
            |      "classDirectories": []
            |    },
            |    "//app": {
            |      "sources": [
            |        "app/Decode.scala",
            |        "app/Main.scala"
            |      ],
            |      "scalacOptions": [],
            |      "javacOptions": [],
            |      "dependencyModules": [
            |        "org.scala-lang:scala-library:2.13.16",
            |        "org.typelevel:cats-core_2.13:2.13.0",
            |        "org.typelevel:cats-kernel_2.13:2.13.0"
            |      ],
            |      "scalaVersion": "2.13.18",
            |      "dependsOn": [
            |        "//core"
            |      ],
            |      "classDirectories": ["<classDirectories-path>"],
            |      "configurations": [
            |        "//app:hello"
            |      ],
            |      "mainClasses": [
            |        {
            |          "className": "main",
            |          "configuration": "//app:hello"
            |        }
            |      ]
            |    }
            |  },
            |  "uncheckedSources": []
            |}""".stripMargin,
      )
      _ <- server.didOpen("core/Hello.scala")
      _ <- server.assertHover(
        "core/Hello.scala",
        s"""|package core
            |
            |import cats.syntax.all._
            |
            |class Hello {
            |  def hel@@lo: String = "Hello"
            |  def catOption: Option[Int] = 1.some
            |
            |}
            |""".stripMargin,
        """|```scala
           |def hello: String
           |```
           |""".stripMargin.hover,
      )
      _ <- server.assertHover(
        "core/Hello.scala",
        s"""|package core
            |
            |import cats.syntax.all._
            |
            |class Hello {
            |  def hello: String = "Hello"
            |  def catOption: Option[Int] = 1.so@@me
            |
            |}
            |""".stripMargin,
        """|```scala
           |def some: Option[Int]
           |```
           |Wrap a value in `Some`.
           |
           |`3.some` is equivalent to `Some(3)`, but the former will have an inferred
           |return type of `Option[Int]` while the latter will have `Some[Int]`.
           |
           |Example:
           |
           |```
           |scala> import cats.syntax.all._
           |scala> 3.some
           |res0: Option[Int] = Some(3)
           |```
           |""".stripMargin.hover,
      )
    } yield ()
  }

  test("bazel-import-mbt-filegroup-srcs") {
    cleanWorkspace()
    for {
      _ <- initialize(
        BazelBuildLayout(
          filegroupBazelWorkspaceLayout,
          V.scala213,
          bazelVersion,
        )
      )
      _ <- server.headServer.connectionProvider.buildServerPromise.future
      mbtFile = workspace.resolve(".metals/mbt.json").readText
      _ = assertNoDiff(
        escapeMbtFile(mbtFile),
        s"""|{
            |  "dependencyModules": [],
            |  "namespaces": {
            |    "//lib": {
            |      "sources": [
            |        "lib/Library.scala",
            |        "lib/More.scala"
            |      ],
            |      "scalacOptions": [],
            |      "javacOptions": [],
            |      "dependencyModules": [],
            |      "scalaVersion": "2.13.18",
            |      "dependsOn": [],
            |      "classDirectories": []
            |    }
            |  },
            |  "uncheckedSources": []
            |}""".stripMargin,
      )
    } yield ()
  }

  test("bazel-import-mbt-single-target") {
    client.selectedServer = Messages.ChooseBuildServer.mbt
    cleanWorkspace()
    for {
      _ <- initialize(
        BazelBuildLayout(
          s"""|$bazelWorkspaceLayout
              |
              |/.bazelproject
              |targets:
              |    //core/...
              |
              |""".stripMargin,
          V.scala213,
          bazelVersion,
          mavenDeps,
        ),
        runAdditionalCommands = pinMaven,
      )
      _ <- server.headServer.connectionProvider.buildServerPromise.future
      mbtFile = workspace.resolve(".metals/mbt.json").readText
      _ = assertNoDiff(escapeMbtFile(mbtFile), singleCoreMbtJson)
      _ <- server.didOpen("core/Hello.scala")
      _ <- server.assertHover(
        "core/Hello.scala",
        s"""|package core
            |
            |import cats.syntax.all._
            |
            |class Hello {
            |  def hel@@lo: String = "Hello"
            |  def catOption: Option[Int] = 1.some
            |
            |}
            |""".stripMargin,
        """|```scala
           |def hello: String
           |```
           |""".stripMargin.hover,
      )
      _ <- server.assertHover(
        "core/Hello.scala",
        s"""|package core
            |
            |import cats.syntax.all._
            |
            |class Hello {
            |  def hello: String = "Hello"
            |  def catOption: Option[Int] = 1.so@@me
            |
            |}
            |""".stripMargin,
        """|```scala
           |def some: Option[Int]
           |```
           |Wrap a value in `Some`.
           |
           |`3.some` is equivalent to `Some(3)`, but the former will have an inferred
           |return type of `Option[Int]` while the latter will have `Some[Int]`.
           |
           |Example:
           |
           |```
           |scala> import cats.syntax.all._
           |scala> 3.some
           |res0: Option[Int] = Some(3)
           |```
           |""".stripMargin.hover,
      )
    } yield ()
  }

  test("bazel-import-mbt-java-workspace") {
    client.selectedServer = Messages.ChooseBuildServer.mbt
    cleanWorkspace()
    for {
      _ <- initialize(
        BazelBuildLayout(
          javaBazelWorkspaceLayout,
          V.scala213,
          bazelVersion,
          javaMavenDeps,
        ),
        runAdditionalCommands = pinMaven,
      )
      _ <- server.headServer.connectionProvider.buildServerPromise.future
      mbtFile = workspace.resolve(".metals/mbt.json").readText
      _ = assertNoDiff(
        escapeMbtFile(mbtFile),
        s"""|{
            |  "dependencyModules": [
            |    {
            |      "id": "org.jsoup:jsoup:1.21.1",
            |      "jar": "<jar-path>",
            |      "sources": "<sources-path>"
            |    }
            |  ],
            |  "namespaces": {
            |    "//lib": {
            |      "sources": [
            |        "lib/Parser.java"
            |      ],
            |      "scalacOptions": [],
            |      "javacOptions": [
            |        "-Xlint:unchecked"
            |      ],
            |      "dependencyModules": [
            |        "org.jsoup:jsoup:1.21.1"
            |      ],
            |      "scalaVersion": "2.13.18",
            |      "dependsOn": [],
            |      "classDirectories": []
            |    },
            |    "//app": {
            |      "sources": [
            |        "app/Main.java"
            |      ],
            |      "scalacOptions": [],
            |      "javacOptions": [],
            |      "dependencyModules": [
            |        "org.jsoup:jsoup:1.21.1"
            |      ],
            |      "scalaVersion": "2.13.18",
            |      "dependsOn": [
            |        "//lib"
            |      ],
            |      "classDirectories": ["<classDirectories-path>"],
            |      "configurations": [
            |        "//app:main"
            |      ],
            |      "mainClasses": [
            |        {
            |          "className": "app.Main",
            |          "configuration": "//app:main"
            |        }
            |      ]
            |    }
            |  },
            |  "uncheckedSources": []
            |}""".stripMargin,
      )
      _ <- server.didOpen("lib/Parser.java")
      _ <- server.didFocus("lib/Parser.java")
      _ <- server.didSave("lib/Parser.java")
      _ <- server.assertHover(
        "lib/Parser.java",
        s"""|package lib;
            |
            |import org.jsoup.Jsoup;
            |import org.jsoup.nodes.Document;
            |
            |public class Parser {
            |  public String title(String html) {
            |    Document document = Jsoup.parse(html);
            |    return document.tit@@le();
            |  }
            |}
            |""".stripMargin,
        """|```java
           |public java.lang.String title()
           |```
           |Get the string contents of the document's `title` element.
           |
           |**Returns:** Trimmed title, or empty string if none set.
           |""".stripMargin.hover,
      )
    } yield ()
  }

  private def writeEmptyJar(path: AbsolutePath): Unit = {
    val jos = new java.util.jar.JarOutputStream(
      new java.io.FileOutputStream(path.toString),
      new java.util.jar.Manifest(),
    )
    jos.close()
  }

  private def scalaImportBazelWorkspaceLayout: String =
    """|/.bazelproject
       |targets:
       |    //...
       |
       |/third_party/BUILD
       |load("@rules_scala//scala:scala_import.bzl", "scala_import")
       |
       |scala_import(
       |    name = "mylib",
       |    jars = ["mylib.jar"],
       |    srcjar = "mylib-sources.jar",
       |    visibility = ["//visibility:public"],
       |)
       |
       |java_import(
       |    name = "myother",
       |    jars = ["myother.jar"],
       |    visibility = ["//visibility:public"],
       |)
       |
       |/third_party/mylib.jar
       |
       |/third_party/mylib-sources.jar
       |
       |/third_party/myother.jar
       |
       |/app/BUILD
       |load("@rules_scala//scala:scala.bzl", "scala_library")
       |
       |scala_library(
       |    name = "app",
       |    srcs = ["App.scala"],
       |    deps = ["//third_party:mylib", "//third_party:myother"],
       |)
       |
       |/app/App.scala
       |package app
       |
       |class App
       |""".stripMargin

  test("bazel-import-mbt-scala-import") {
    cleanWorkspace()
    for {
      _ <- initialize(
        BazelBuildLayout(
          scalaImportBazelWorkspaceLayout,
          V.scala213,
          bazelVersion,
        ),
        runAdditionalCommands = { workspace =>
          writeEmptyJar(workspace.resolve("third_party/mylib.jar"))
          writeEmptyJar(workspace.resolve("third_party/mylib-sources.jar"))
          writeEmptyJar(workspace.resolve("third_party/myother.jar"))
        },
      )
      _ <- server.headServer.connectionProvider.buildServerPromise.future
      mbtFile = workspace.resolve(".metals/mbt.json").readText
      _ = assertNoDiff(
        escapeMbtFile(mbtFile),
        s"""|{
            |  "dependencyModules": [
            |    {
            |      "id": "third_party:mylib.jar:local",
            |      "jar": "<jar-path>",
            |      "sources": "<sources-path>"
            |    },
            |    {
            |      "id": "third_party:myother.jar:local",
            |      "jar": "<jar-path>"
            |    }
            |  ],
            |  "namespaces": {
            |    "//third_party": {
            |      "sources": [],
            |      "scalacOptions": [],
            |      "javacOptions": [],
            |      "dependencyModules": [
            |        "third_party:mylib.jar:local",
            |        "third_party:myother.jar:local"
            |      ],
            |      "scalaVersion": "2.13.18",
            |      "dependsOn": [],
            |      "classDirectories": []
            |    },
            |    "//app": {
            |      "sources": [
            |        "app/App.scala"
            |      ],
            |      "scalacOptions": [],
            |      "javacOptions": [],
            |      "dependencyModules": [
            |        "third_party:mylib.jar:local",
            |        "third_party:myother.jar:local"
            |      ],
            |      "scalaVersion": "2.13.18",
            |      "dependsOn": [
            |        "//third_party"
            |      ],
            |      "classDirectories": []
            |    }
            |  },
            |  "uncheckedSources": []
            |}""".stripMargin,
      )
    } yield ()
  }

  private def kotlinBazelWorkspaceLayout: String =
    """|/.bazelproject
       |targets:
       |    //...
       |
       |/third_party/BUILD
       |load("@rules_kotlin//kotlin:jvm.bzl", "kt_jvm_import")
       |
       |kt_jvm_import(
       |    name = "kotlinlib",
       |    jar = "kotlinlib.jar",
       |    srcjar = "kotlinlib-sources.jar",
       |    visibility = ["//visibility:public"],
       |)
       |
       |kt_jvm_import(
       |    name = "kotlinother",
       |    jars = ["kotlinother.jar"],
       |    visibility = ["//visibility:public"],
       |)
       |
       |/lib/BUILD
       |load("@rules_kotlin//kotlin:jvm.bzl", "kt_jvm_library")
       |
       |kt_jvm_library(
       |    name = "lib",
       |    srcs = ["Lib.kt"],
       |    deps = ["//third_party:kotlinlib", "//third_party:kotlinother"],
       |    visibility = ["//visibility:public"],
       |)
       |
       |/lib/Lib.kt
       |package lib
       |
       |fun greeting(): String = "hello"
       |
       |/javalib/BUILD
       |java_library(
       |    name = "javalib",
       |    srcs = ["Use.java"],
       |    deps = ["//third_party:kotlinlib"],
       |)
       |
       |/javalib/Use.java
       |package javalib;
       |
       |public class Use {}
       |
       |/app/BUILD
       |load("@rules_kotlin//kotlin:jvm.bzl", "kt_jvm_binary")
       |
       |kt_jvm_binary(
       |    name = "main",
       |    srcs = ["Main.kt"],
       |    main_class = "app.MainKt",
       |    deps = ["//lib"],
       |)
       |
       |/app/Main.kt
       |package app
       |
       |fun main() = println(lib.greeting())
       |
       |/apptest/BUILD
       |load("@rules_kotlin//kotlin:jvm.bzl", "kt_jvm_test")
       |
       |kt_jvm_test(
       |    name = "main_test",
       |    srcs = ["MainTest.kt"],
       |    test_class = "apptest.MainTest",
       |    deps = ["//lib"],
       |)
       |
       |/apptest/MainTest.kt
       |package apptest
       |
       |class MainTest
       |""".stripMargin

  test("bazel-import-mbt-kotlin") {
    cleanWorkspace()
    for {
      _ <- initialize(
        BazelBuildLayout(
          kotlinBazelWorkspaceLayout,
          V.scala213,
          bazelVersion,
        ),
        runAdditionalCommands = { workspace =>
          workspace
            .resolve("MODULE.bazel")
            .appendText(
              "\nbazel_dep(name = \"rules_kotlin\", version = \"1.9.6\")\n"
            )
          writeEmptyJar(workspace.resolve("third_party/kotlinlib.jar"))
          writeEmptyJar(workspace.resolve("third_party/kotlinlib-sources.jar"))
          writeEmptyJar(workspace.resolve("third_party/kotlinother.jar"))
        },
      )
      _ <- server.headServer.connectionProvider.buildServerPromise.future
      mbtFile = workspace.resolve(".metals/mbt.json").readText
      _ = assert(mbtFile.contains("/bin/app/main.jar\""), mbtFile)
      _ = assert(mbtFile.contains("/bin/apptest/main_test.jar\""), mbtFile)
      _ = assert(
        mbtFile.contains("/third_party/kotlinlib-sources.jar\""),
        mbtFile,
      )
      _ = assertNoDiff(
        escapeMbtFile(mbtFile),
        s"""|{
            |  "dependencyModules": [
            |    {
            |      "id": "third_party:kotlinlib.jar:local",
            |      "jar": "<jar-path>",
            |      "sources": "<sources-path>"
            |    },
            |    {
            |      "id": "third_party:kotlinother.jar:local",
            |      "jar": "<jar-path>"
            |    }
            |  ],
            |  "namespaces": {
            |    "//apptest": {
            |      "sources": [
            |        "apptest/MainTest.kt"
            |      ],
            |      "scalacOptions": [],
            |      "javacOptions": [],
            |      "dependencyModules": [
            |        "third_party:kotlinlib.jar:local",
            |        "third_party:kotlinother.jar:local"
            |      ],
            |      "scalaVersion": "2.13.18",
            |      "dependsOn": [
            |        "//lib"
            |      ],
            |      "classDirectories": ["<classDirectories-path>"],
            |      "configurations": [
            |        "//apptest:main_test"
            |      ],
            |      "testClasses": [
            |        {
            |          "className": "apptest.MainTest",
            |          "sourcePath": "apptest/MainTest.kt",
            |          "configuration": "//apptest:main_test"
            |        }
            |      ]
            |    },
            |    "//third_party": {
            |      "sources": [],
            |      "scalacOptions": [],
            |      "javacOptions": [],
            |      "dependencyModules": [
            |        "third_party:kotlinlib.jar:local",
            |        "third_party:kotlinother.jar:local"
            |      ],
            |      "scalaVersion": "2.13.18",
            |      "dependsOn": [],
            |      "classDirectories": []
            |    },
            |    "//lib": {
            |      "sources": [
            |        "lib/Lib.kt"
            |      ],
            |      "scalacOptions": [],
            |      "javacOptions": [],
            |      "dependencyModules": [
            |        "third_party:kotlinlib.jar:local",
            |        "third_party:kotlinother.jar:local"
            |      ],
            |      "scalaVersion": "2.13.18",
            |      "dependsOn": [
            |        "//third_party"
            |      ],
            |      "classDirectories": []
            |    },
            |    "//app": {
            |      "sources": [
            |        "app/Main.kt"
            |      ],
            |      "scalacOptions": [],
            |      "javacOptions": [],
            |      "dependencyModules": [
            |        "third_party:kotlinlib.jar:local",
            |        "third_party:kotlinother.jar:local"
            |      ],
            |      "scalaVersion": "2.13.18",
            |      "dependsOn": [
            |        "//lib"
            |      ],
            |      "classDirectories": ["<classDirectories-path>"],
            |      "configurations": [
            |        "//app:main"
            |      ],
            |      "mainClasses": [
            |        {
            |          "className": "app.MainKt",
            |          "configuration": "//app:main"
            |        }
            |      ]
            |    },
            |    "//javalib": {
            |      "sources": [
            |        "javalib/Use.java"
            |      ],
            |      "scalacOptions": [],
            |      "javacOptions": [],
            |      "dependencyModules": [
            |        "third_party:kotlinlib.jar:local"
            |      ],
            |      "scalaVersion": "2.13.18",
            |      "dependsOn": [
            |        "//third_party"
            |      ],
            |      "classDirectories": []
            |    }
            |  },
            |  "uncheckedSources": []
            |}""".stripMargin,
      )
    } yield ()
  }

  test("bazel-import-mbt-workspace-namespace-choice") {
    client.selectedServer = Messages.ChooseBuildServer.mbt
    cleanWorkspace()
    client.chooseBazelMbtNamespaceMode =
      Messages.BazelMbtNamespaceChoice.workspace
    for {
      _ <- initialize(
        BazelBuildLayout(
          bazelWorkspaceLayout,
          V.scala213,
          bazelVersion,
          mavenDeps,
        ),
        runAdditionalCommands = pinMaven,
      )
      _ <- server.headServer.connectionProvider.buildServerPromise.future
      mbtFile = workspace.resolve(".metals/mbt.json").readText
      _ = assertContains(
        client.workspaceMessageRequests,
        Messages.BazelMbtNamespaceChoice.params().getMessage(),
      )
      _ = assertNoDiff(
        escapeMbtFile(mbtFile),
        s"""|{
            |  "dependencyModules": [
            |    {
            |      "id": "org.scala-lang:scala-library:2.13.16",
            |      "jar": "<jar-path>",
            |      "sources": "<sources-path>"
            |    },
            |    {
            |      "id": "org.typelevel:cats-core_2.13:2.13.0",
            |      "jar": "<jar-path>",
            |      "sources": "<sources-path>"
            |    },
            |    {
            |      "id": "org.typelevel:cats-kernel_2.13:2.13.0",
            |      "jar": "<jar-path>",
            |      "sources": "<sources-path>"
            |    }
            |  ],
            |  "namespaces": {
            |    "bazel-workspace": {
            |      "sources": [
            |        "app/Decode.scala",
            |        "app/Main.scala",
            |        "core/Bar.scala",
            |        "core/Hello.scala"
            |      ],
            |      "scalacOptions": [],
            |      "javacOptions": [],
            |      "dependencyModules": [
            |        "org.scala-lang:scala-library:2.13.16",
            |        "org.typelevel:cats-core_2.13:2.13.0",
            |        "org.typelevel:cats-kernel_2.13:2.13.0"
            |      ],
            |      "scalaVersion": "2.13.18",
            |      "dependsOn": [],
            |      "classDirectories": ["<classDirectories-path>"],
            |      "configurations": [
            |        "//app:hello"
            |      ],
            |      "mainClasses": [
            |        {
            |          "className": "main",
            |          "configuration": "//app:hello"
            |        }
            |      ]
            |    }
            |  },
            |  "uncheckedSources": []
            |}""".stripMargin,
      )
    } yield ()
  }

  // A source declared in the root BUILD file has the root-package label
  // `//:Greeter.scala` (empty package). Its consumer lives in a sub-package so
  // navigation must cross from `//app` into the root-package source.
  private def rootPackageWorkspaceLayout: String =
    """|/.bazelproject
       |targets:
       |    //...
       |
       |/BUILD
       |load("@rules_scala//scala:scala.bzl", "scala_library")
       |
       |scala_library(
       |    name = "greeter",
       |    srcs = ["Greeter.scala"],
       |    visibility = ["//visibility:public"],
       |)
       |
       |/Greeter.scala
       |package greeter
       |
       |object Greeter {
       |
       |  /** Build a friendly greeting for the given name. */
       |  def greet(name: String): String =
       |    "Hello, " + name + "!"
       |
       |}
       |
       |/app/BUILD
       |load("@rules_scala//scala:scala.bzl", "scala_binary")
       |
       |scala_binary(
       |    name = "app",
       |    srcs = ["Main.scala"],
       |    main_class = "app.Main",
       |    deps = ["//:greeter"],
       |)
       |
       |/app/Main.scala
       |package app
       |
       |import greeter.Greeter
       |
       |object Main {
       |
       |  def main(args: Array[String]): Unit =
       |    println(Greeter.greet("World"))
       |
       |}
       |""".stripMargin

  test("bazel-import-mbt-root-package-navigation") {
    client.selectedServer = Messages.ChooseBuildServer.mbt
    cleanWorkspace()
    for {
      _ <- initialize(
        BazelBuildLayout(rootPackageWorkspaceLayout, V.scala213, bazelVersion)
      )
      _ <- server.headServer.connectionProvider.buildServerPromise.future
      mbtFile = workspace.resolve(".metals/mbt.json").readText
      _ = assertNoDiff(
        escapeMbtFile(mbtFile),
        s"""|{
            |  "dependencyModules": [],
            |  "namespaces": {
            |    "//": {
            |      "sources": [
            |        "Greeter.scala"
            |      ],
            |      "scalacOptions": [],
            |      "javacOptions": [],
            |      "dependencyModules": [],
            |      "scalaVersion": "2.13.18",
            |      "dependsOn": [],
            |      "classDirectories": []
            |    },
            |    "//app": {
            |      "sources": [
            |        "app/Main.scala"
            |      ],
            |      "scalacOptions": [],
            |      "javacOptions": [],
            |      "dependencyModules": [],
            |      "scalaVersion": "2.13.18",
            |      "dependsOn": [
            |        "//"
            |      ],
            |      "classDirectories": ["<classDirectories-path>"],
            |      "configurations": [
            |        "//app:app"
            |      ],
            |      "mainClasses": [
            |        {
            |          "className": "app.Main",
            |          "configuration": "//app:app"
            |        }
            |      ]
            |    }
            |  },
            |  "uncheckedSources": []
            |}""".stripMargin,
      )
      _ <- server.didOpen("app/Main.scala")
      _ = assertNoDiagnostics()
      _ <- server.assertHover(
        "app/Main.scala",
        """|package app
           |
           |import greeter.Greeter
           |
           |object Main {
           |
           |  def main(args: Array[String]): Unit =
           |    println(Greeter.gr@@eet("World"))
           |
           |}
           |""".stripMargin,
        """|```scala
           |def greet(name: String): String
           |```
           |Build a friendly greeting for the given name.
           |""".stripMargin.hover,
      )
      _ <- assertDefinitionAtLocation(
        "app/Main.scala",
        "Greeter.gr@@eet",
        "Greeter.scala",
      )
      _ <- server.assertReferencesSubquery(
        "Greeter.scala",
        "def gr@@eet",
        """|Greeter.scala:6:7: reference
           |  def greet(name: String): String =
           |      ^^^^^
           |app/Main.scala:8:21: reference
           |    println(Greeter.greet("World"))
           |                    ^^^^^
           |""".stripMargin,
      )
    } yield ()
  }

  /**
   * A `scala_test` whose sources live under `src/test/scala/...` while the
   * declared package is `example`. Path-as-package would export
   * `src.test.scala.example.FooSpec`; import must strip the source root and
   * expose `example.FooSpec`.
   */
  private def srcTestPackageMismatchLayout: String =
    """|/.bazelproject
       |targets:
       |    //...
       |
       |/src/test/BUILD
       |load("@rules_scala//scala:scala.bzl", "scala_test")
       |
       |scala_test(
       |    name = "FooSpec",
       |    srcs = ["scala/example/inner/FooSpec.scala"],
       |    deps = ["@maven//:org_scalatest_scalatest_2_13"],
       |)
       |
       |/src/test/scala/example/inner/FooSpec.scala
       |package example
       |
       |import org.scalatest.funsuite.AnyFunSuite
       |
       |class FooSpec extends AnyFunSuite {
       |  test("ok") { assert(true) }
       |}
       |""".stripMargin

  test("bazel-import-mbt-src-test-package-mismatch") {
    client.selectedServer = Messages.ChooseBuildServer.mbt
    cleanWorkspace()
    val testFile = "src/test/scala/example/inner/FooSpec.scala"
    for {
      _ <- initialize(
        BazelBuildLayout(
          srcTestPackageMismatchLayout,
          V.scala213,
          bazelVersion,
          List("org.scalatest:scalatest_2.13:3.2.19"),
          includeScalatest = true,
        ),
        runAdditionalCommands = pinMaven,
      )
      _ <- server.headServer.connectionProvider.buildServerPromise.future
      mbtFile = workspace.resolve(".metals/mbt.json").readText
      escaped = escapeMbtFile(mbtFile)
      _ = {
        assert(
          escaped.contains(""""className": "example.FooSpec""""),
          s"expected test class from declared package, got:\n$escaped",
        )
        assert(
          !escaped.contains("src.test.scala"),
          s"test class name must not include src/test/scala path segments:\n$escaped",
        )
      }
      _ <- server.didOpen(testFile)
      testSuites <- server.discoverTestSuites(List(testFile))
    } yield {
      val testEvents = testSuites.flatMap(_.events.toArray.toSeq)
      assert(
        testEvents.exists(_.toString.contains("example.FooSpec")),
        s"Expected to expose example.FooSpec from src/test, got: ${testEvents.mkString(", ")}",
      )
    }
  }

  test("bazel-import-mbt-custom-maven-hub") {
    val hub = "custom_maven"
    client.selectedServer = Messages.ChooseBuildServer.mbt
    cleanWorkspace()
    for {
      _ <- initialize(
        BazelBuildLayout(
          customHubWorkspaceLayout(hub),
          V.scala213,
          bazelVersion,
          mavenDeps,
          Some(hub),
        ),
        runAdditionalCommands = pinHub(hub),
      )
      _ <- server.headServer.connectionProvider.buildServerPromise.future
      mbtFile = workspace.resolve(".metals/mbt.json").readText
      // Identical to the single-target result: the hub name
      // does not appear in the imported model.
      _ = assertNoDiff(escapeMbtFile(mbtFile), singleCoreMbtJson)
    } yield ()
  }

  private val globSrcsLayout =
    """|/src/test/BUILD
       |load("@rules_scala//scala:scala.bzl", "scala_test")
       |
       |scala_test(
       |    name = "foo",
       |    srcs = glob(["scala/**/*.scala"]),
       |    visibility = ["//visibility:public"],
       |)
       |/src/test/scala/foo/FooTest.scala
       |package foo
       |class FooTest
       |/src/test/scala/bar/BarTest.scala
       |package bar
       |class BarTest
       |""".stripMargin

  test("bazel-import-test-glob-files") {

    client.selectedServer = Messages.ChooseBuildServer.mbt
    cleanWorkspace()
    client.chooseBazelMbtNamespaceMode =
      Messages.BazelMbtNamespaceChoice.packages
    for {
      _ <- initialize(
        BazelBuildLayout(
          globSrcsLayout,
          V.scala213,
          bazelVersion,
          mavenDeps,
        ),
        runAdditionalCommands = pinMaven,
      )
      _ <- server.headServer.connectionProvider.buildServerPromise.future
      mbtFile = workspace.resolve(".metals/mbt.json").readText
      _ = assertContains(
        client.workspaceMessageRequests,
        Messages.BazelMbtNamespaceChoice.params().getMessage(),
      )
      _ = assertNoDiff(
        escapeMbtFile(mbtFile),
        s"""|{
            |  "dependencyModules": [
            |    {
            |      "id": "org.scala-lang:scala-library:2.13.16",
            |      "jar": "<jar-path>",
            |      "sources": "<sources-path>"
            |    },
            |    {
            |      "id": "org.typelevel:cats-core_2.13:2.13.0",
            |      "jar": "<jar-path>",
            |      "sources": "<sources-path>"
            |    },
            |    {
            |      "id": "org.typelevel:cats-kernel_2.13:2.13.0",
            |      "jar": "<jar-path>",
            |      "sources": "<sources-path>"
            |    }
            |  ],
            |  "namespaces": {
            |    "//src/test": {
            |      "sources": [
            |        "src/test/scala/bar/BarTest.scala",
            |        "src/test/scala/foo/FooTest.scala"
            |      ],
            |      "scalacOptions": [],
            |      "javacOptions": [],
            |      "dependencyModules": [],
            |      "scalaVersion": "2.13.18",
            |      "dependsOn": [],
            |      "classDirectories": ["<classDirectories-path>"],
            |      "configurations": [
            |        "//src/test:foo"
            |      ],
            |      "testClasses": [
            |        {
            |          "className": "bar.BarTest",
            |          "sourcePath": "src/test/scala/bar/BarTest.scala",
            |          "configuration": "//src/test:foo"
            |        },
            |        {
            |          "className": "foo.FooTest",
            |          "sourcePath": "src/test/scala/foo/FooTest.scala",
            |          "configuration": "//src/test:foo"
            |        }
            |      ]
            |    }
            |  },
            |  "uncheckedSources": []
            |}""".stripMargin,
      )
    } yield ()
  }

  test("bazel-import-mbt-mixed-scala-versions") {
    cleanWorkspace()
    for {
      _ <- initialize(
        BazelBuildLayout(mixedScalaVersionsLayout, V.scala213, bazelVersion)
      )
      _ <- server.headServer.connectionProvider.buildServerPromise.future
      mbtFile = workspace.resolve(".metals/mbt.json").readText
      _ = assertNoDiff(
        escapeMbtFile(mbtFile),
        s"""|{
            |  "dependencyModules": [],
            |  "namespaces": {
            |    "//lib2": {
            |      "sources": [
            |        "lib2/Lib2.scala"
            |      ],
            |      "scalacOptions": [],
            |      "javacOptions": [],
            |      "dependencyModules": [],
            |      "scalaVersion": "${V.scala213}",
            |      "dependsOn": [],
            |      "classDirectories": []
            |    },
            |    "//lib3": {
            |      "sources": [
            |        "lib3/Lib3.scala"
            |      ],
            |      "scalacOptions": [],
            |      "javacOptions": [],
            |      "dependencyModules": [],
            |      "scalaVersion": "${V.scala3}",
            |      "dependsOn": [],
            |      "classDirectories": []
            |    }
            |  },
            |  "uncheckedSources": []
            |}""".stripMargin,
      )
    } yield ()
  }

  test("bazel-import-mbt-excluded-targets") {
    client.selectedServer = Messages.ChooseBuildServer.mbt
    cleanWorkspace()
    for {
      _ <- initialize(
        BazelBuildLayout(
          s"""|$bazelWorkspaceLayout
              |
              |/.bazelproject
              |targets:
              |    //...:all
              |    -//app/...:all
              |
              |""".stripMargin,
          V.scala213,
          bazelVersion,
          mavenDeps,
        ),
        runAdditionalCommands = pinMaven,
      )
      _ <- server.headServer.connectionProvider.buildServerPromise.future
      mbtFile = workspace.resolve(".metals/mbt.json").readText
      _ = assertNoDiff(escapeMbtFile(mbtFile), singleCoreMbtJson)
      _ <- server.didOpen("core/Hello.scala")
      _ <- server.assertHover(
        "core/Hello.scala",
        s"""|package core
            |
            |import cats.syntax.all._
            |
            |class Hello {
            |  def hel@@lo: String = "Hello"
            |  def catOption: Option[Int] = 1.some
            |
            |}
            |""".stripMargin,
        """|```scala
           |def hello: String
           |```
           |""".stripMargin.hover,
      )
    } yield ()
  }

}
