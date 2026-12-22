import scala.collection.mutable
import scala.sys.process._
import Developers._
import Tests._

Global / onChangedBuildSource := ReloadOnSourceChanges

// For testing nightlies
Global / resolvers += "scala-nightlies" at
  "https://repo.scala-lang.org/artifactory/maven-nightlies"

def localSnapshotVersion = "1.6.10-SNAPSHOT"
def latestReleaseVersion = "1.6.9"
def isCI = System.getenv("CI") != null
def isTest = System.getenv("METALS_TEST") != null

def isScala211(v: Option[(Long, Long)]): Boolean = v.contains((2, 11))
def isScala212(v: Option[(Long, Long)]): Boolean = v.contains((2, 12))
def isScala213(v: Option[(Long, Long)]): Boolean = v.contains((2, 13))
def isScala2(v: Option[(Long, Long)]): Boolean = v.exists(_._1 == 2)
def isScala3(v: Option[(Long, Long)]): Boolean = v.exists(_._1 == 3)

def crossSetting[A](
    scalaVersion: String,
    if211: List[A] = Nil,
    if213: List[A] = Nil,
    if3: List[A] = Nil,
    if212: List[A] = Nil,
): List[A] =
  CrossVersion.partialVersion(scalaVersion) match {
    case partialVersion if isScala211(partialVersion) => if211 ::: if212
    case partialVersion if isScala212(partialVersion) => if212
    case partialVersion if isScala213(partialVersion) => if212 ::: if213
    case partialVersion if isScala3(partialVersion) => if3
    case _ => Nil
  }

logo := Welcome.logo
usefulTasks := Welcome.tasks

ThisBuild / semanticdbVersion := V.semanticdb(scalaVersion.value)

inThisBuild(
  List(
    version ~= { dynVer =>
      if (isCI && !isTest) dynVer
      else localSnapshotVersion // only for local publishing
    },
    scalaVersion := V.scala213,
    crossScalaVersions := List(V.scala213),
    organization := "org.scalameta",
    licenses := Seq(License.Apache2),
    homepage := Some(uri("https://github.com/scalameta/metals")),
    developers := metalsDevs,
    testFrameworks := List(),
    // Keep class directories on the classpath. sbt 2 defaults to JARs, which
    // breaks tests that read SemanticDB and class files from the input project.
    exportJars := false,
    dependencyOverrides += V.guava,
    // faster publishLocal:
    packageDoc / publishArtifact := sys.env.contains("CI"),
    packageSrc / publishArtifact := sys.env.contains("CI"),
  )
)

Global / onLoad ~= { old =>
  val script =
    """|#!/bin/sh
       |set -eux
       |head=$(git rev-parse HEAD)
       |if ! cut -d' ' -f2 | grep -qx "$head"; then
       |  echo "pre-push: HEAD is not pushed, skipping scalafmt"
       |  exit 0
       |fi
       |remote=$(git remote -v | awk '$3 == "(fetch)" &&
       |  $2 ~ "github[.]com[:/]scalameta/metals([.]git)?$" {print $1; exit}')
       |bin/scalafmt --diff --diff-branch "${remote:+$remote/}main"
       |git diff --exit-code
       |""".stripMargin
  if (!scala.util.Properties.isWin) {
    import java.nio.file._
    val gitDir = Paths.get(".git")
    // a worktree has a .git file
    if (Files.isDirectory(gitDir)) {
      val hooksDir = gitDir.resolve("hooks")
      Files.createDirectories(hooksDir)
      val prePush = hooksDir.resolve("pre-push")
      Files.write(prePush, script.getBytes())
      prePush.toFile.setExecutable(true)
    }
  }
  old
}
Global / cancelable := true
Global / excludeLintKeys += scalafixConfig

addCommandAlias("scalafixAll", "all Compile/scalafix Test/scalafix")
addCommandAlias("scalafixCheck", "; scalafix --check ; Test/scalafix --check")
addCommandAlias(
  "downloadDependencies",
  "+publishLocal; metals/runMain scala.meta.metals.DownloadDependencies ",
)

def configureMtagsScalaVersionDynamically(
    state: State,
    scalaV: String,
): State = {
  val scalaVersionSettings =
    List(
      mtagsShared / scalaVersion := scalaV,
      mtest / scalaVersion := scalaV,
      mtags / scalaVersion := scalaV,
      cross / scalaVersion := scalaV,
    )

  val extracted = Project.extract(state)
  extracted
    .appendWithSession(
      scalaVersionSettings,
      state,
    )
}

commands ++= Seq(
  Command.command("save-expect") { s =>
    "unit/Test/runMain tests.SaveExpect" :: "quick-publish-local" :: "slow/Test/runMain tests.feature.SlowSaveExpect" :: s
  },
  Command.command("quick-publish-local") { s =>
    val publishMtags = V.quickPublishScalaVersions.foldLeft(s) { case (st, v) =>
      runMtagsPublishLocal(st, v, localSnapshotVersion)
    }
    "interfaces/publishLocal" ::
      s"++${V.scala213} metals/publishLocal" ::
      "mtags-java/publishLocal" ::
      publishMtags
  },
)

// -Xlint is unusable because of
// https://github.com/scala/bug/issues/10448
def lintingOptions(scalaVersion: String) = {
  val unused213 = "-Wunused"
  val unused3 = "-Wunused:all"
  val common = List(
    "-Xsource:3",
    // desugaring of for yield caused pattern var to complain
    // https://github.com/scala/bug/issues/10287
    "-Wconf:msg=in anonymous function is never used:silent",
    // silence unused parameters in mtags in abstract methods
    "-Wconf:src=*.BasePCSuite.scala&msg=parameter (scalaVersion|classpath) in method (extraDependencies|scalacOptions):silent",
    "-Wconf:src=*.CodeLens.scala&msg=parameter (textDocumentWithPath|path) in method codeLenses is never used:silent",
    "-Wconf:src=*.Completions.scala&msg=parameter (member|m) in method (isCandidate|isPrioritized):silent",
    "-Wconf:src=*.JavacMtags.scala&msg=parameter (ctor|method) in method (visitConstructor|visitMethod):silent",
    "-Wconf:src=*.MtagsIndexer.scala&msg=parameter owner in method visitOccurrence:silent",
    "-Wconf:src=*.ScaladocParser.scala&msg=parameter (pos|message) in method reportError:silent",
    "-Wconf:src=*.TreeViewProvider.scala&msg=parameter params in method (children|parent) is never used:silent",
    "-Wconf:src=*.InheritanceContext.scala&msg=parameter ec in method getLocations is never used:silent",
    "-Wconf:src=*.CompilerWrapper.scala&msg=parameter params in method compiler is never used:silent",
    "-Wconf:src=*.MetalsLanguageClient.scala&msg=parameter params in method showMessageRequest is never used:silent",
    // silence "The outer reference in this type test cannot be checked at run time."
    "-Wconf:src=.*(CompletionProvider|ArgCompletions|Completions|Keywords|IndentOnPaste).scala&msg=The outer reference:silent",
  )
  crossSetting(
    scalaVersion,
    if213 = unused213 :: common,
    if3 = unused3 :: Nil,
    if211 = List("-Ywarn-unused-import"),
  )
}

val sharedJavacOptions = List(
  Compile / javacOptions ++= {
    if (sys.props("java.version").startsWith("17"))
      Nil
    else
      Seq("--release", "17")
  }
)

val sharedJavaOptions = Seq(
  "--add-exports=jdk.compiler/com.sun.tools.javac.api=ALL-UNNAMED",
  "--add-exports=jdk.compiler/com.sun.tools.javac.code=ALL-UNNAMED",
  "--add-exports=jdk.compiler/com.sun.tools.javac.comp=ALL-UNNAMED",
  "--add-exports=jdk.compiler/com.sun.tools.javac.file=ALL-UNNAMED",
  "--add-exports=jdk.compiler/com.sun.tools.javac.jvm=ALL-UNNAMED",
  "--add-exports=jdk.compiler/com.sun.tools.javac.main=ALL-UNNAMED",
  "--add-exports=jdk.compiler/com.sun.tools.javac.model=ALL-UNNAMED",
  "--add-exports=jdk.compiler/com.sun.tools.javac.parser=ALL-UNNAMED",
  "--add-exports=jdk.compiler/com.sun.tools.javac.processing=ALL-UNNAMED",
  "--add-exports=jdk.compiler/com.sun.tools.javac.resources=ALL-UNNAMED",
  "--add-exports=jdk.compiler/com.sun.tools.javac.tree=ALL-UNNAMED",
  "--add-exports=jdk.compiler/com.sun.tools.javac.util=ALL-UNNAMED",
  "--add-opens=jdk.compiler/com.sun.tools.javac.code=ALL-UNNAMED",
  "--add-opens=jdk.compiler/com.sun.tools.javac.comp=ALL-UNNAMED",
  "--add-opens=jdk.compiler/com.sun.tools.javac.file=ALL-UNNAMED",
  "--add-opens=jdk.compiler/com.sun.tools.javac.parser=ALL-UNNAMED",
)

val sharedScalacOptions = List(
  scalacOptions ++= {
    CrossVersion.partialVersion(scalaVersion.value) match {
      //  Scala 2.12 and 2.11 cannot output for JDKs > 8
      case partialVersion if isScala211(partialVersion) =>
        List("-target:jvm-1.8", "-Yrangepos", "-Xexperimental")
      case partialVersion if isScala212(partialVersion) =>
        List("-Yrangepos", "-Xexperimental")
      case partialVersion if isScala3(partialVersion) =>
        List("-Xtarget:17", "-language:implicitConversions", "-Xsemanticdb")
      case _ =>
        List("-target:17", "-Yrangepos")
    }
  }
)

val sharedSettings = sharedJavacOptions ++ sharedScalacOptions ++ List(
  Compile / doc / sources := Seq.empty,
  libraryDependencies ++= crossSetting(
    scalaVersion.value,
    if212 = List(
      compilerPlugin(
        ("org.scalameta" % "semanticdb-scalac" % V.semanticdb(
          scalaVersion.value
        )).cross(CrossVersion.full)
      )
    ),
  ),
  libraryDependencies ++= {
    if (isCI) Nil
    // NOTE(olafur) pprint is indispensable for me while developing, I can't
    // use println anymore for debugging because pprint.log is 100 times better.
    else List("com.lihaoyi" %% "pprint" % V.pprint)
  },
  scalacOptions ++= lintingOptions(scalaVersion.value),
)

lazy val interfaces = project
  .in(file("mtags-interfaces"))
  .settings(
    moduleName := "mtags-interfaces",
    autoScalaLibrary := false,
    mimaPreviousArtifacts := Set(
      "org.scalameta" % "mtags-interfaces" % "1.2.2",
      "org.scalameta" % "mtags-interfaces" % "1.3.2",
      "org.scalameta" % "mtags-interfaces" % "1.4.2",
      "org.scalameta" % "mtags-interfaces" % "1.5.2",
      "org.scalameta" % "mtags-interfaces" % "1.6.7",
    ),
    crossPaths := false,
    libraryDependencies ++= List(
      V.lsp4j
    ),
    javacOptions := Seq("--release", "8"),
    crossVersion := CrossVersion.disabled,
    Compile / doc / javacOptions ++= List(
      "-tag",
      "implNote:a:Implementation Note:",
    ),
  )

lazy val mtagsShared = project
  .in(file("mtags-shared"))
  .settings(sharedSettings)
  .settings(
    moduleName := "mtags-shared",
    crossTarget := target.value / s"scala-${scalaVersion.value}",
    // Dotty depends on Scala 2.13 for compatibility guarantees for from-source compilation.
    crossScalaVersions := V.supportedScalaVersions,
    scalacOptions --= crossSetting(
      scalaVersion.value,
      if213 = List("-target:17"),
    ),
    scalacOptions ++= crossSetting(
      scalaVersion.value,
      if213 = List("-release:8", "-target:8"),
    ),
    crossVersion := CrossVersion.full,
    Compile / packageSrc / publishArtifact := true,
    libraryDependencies ++= List(
      "org.lz4" % "lz4-java" % "1.8.1",
      "com.google.protobuf" % "protobuf-java" % "4.37.1",
      V.guava,
      "io.get-coursier" % "interface" % V.coursierInterfaces,
    ),
  )
  .dependsOn(interfaces)

def multiScalaDirectories(root: File, scalaVersion: String) = {
  val base = root / "src" / "main"
  val result = mutable.ListBuffer.empty[File]
  val partialVersion = CrossVersion.partialVersion(scalaVersion)
  partialVersion.collect { case (major, minor) =>
    result += base / s"scala-$major.$minor"
  }
  if (isScala2(partialVersion)) {
    result += base / "scala-2"
  }
  if (isScala3(partialVersion)) {
    result += base / "scala-3"
  }
  result += base / s"scala-$scalaVersion"
  result.toList
}

def withExcludes(moduleId: ModuleID) =
  moduleId
    .exclude("org.scala-lang", "scala-reflect")
    .exclude("org.scala-lang", "scala-compiler")
    // the correct one should be brought in by the scala 3 compiler
    .exclude("org.scala-lang", "scala-library")
    .exclude(
      "com.lihaoyi",
      "geny_2.13",
    ) // avoid 2.13 and 3 on the classpath since we rely on it directly
    .exclude(
      "com.lihaoyi",
      "sourcecode_2.13",
    ) // avoid 2.13 and 3 on the classpath since it comes in via pprint

def scala3SemanticdbDependency: ModuleID = withExcludes(
  ("org.scalameta" %% s"semanticdb-shared" % V.scalameta)
    .cross(CrossVersion.for3Use2_13)
)

def scala3ScalametaDependency: ModuleID = withExcludes(
  ("org.scalameta" %% "scalameta" % V.scalameta)
    .cross(CrossVersion.for3Use2_13)
)

val mtagsSettings = List(
  crossScalaVersions := V.supportedScalaVersions,
  crossTarget := target.value / s"scala-${scalaVersion.value}",
  crossVersion := CrossVersion.full,
  Compile / unmanagedSourceDirectories ++= multiScalaDirectories(
    (ThisBuild / baseDirectory).value / "mtags",
    scalaVersion.value,
  ),
  libraryDependencies ++= Seq(
    "com.lihaoyi" %% "geny" % V.genyVersion,
    "org.scala-lang.modules" %% "scala-java8-compat" % V.java8Compat,
    "org.jsoup" % "jsoup" % V.jsoup, // for extracting HTML from javadocs
    // for ivy completions
    "io.get-coursier" % "interface" % V.coursierInterfaces,
    "org.lz4" % "lz4-java" % "1.8.1",
  ),
  libraryDependencies ++= {
    crossSetting(
      scalaVersion.value,
      if212 = List(
        // for token edit-distance used by goto definition
        "com.googlecode.java-diff-utils" % "diffutils" % "1.3.0",
        ("org.scalameta" % "semanticdb-scalac-core" % V.semanticdb(
          scalaVersion.value
        )).cross(CrossVersion.full),
      ),
      if3 = List(
        "org.scala-lang" %% "scala3-compiler" % scalaVersion.value,
        scala3ScalametaDependency,
        scala3SemanticdbDependency,
      ),
    )
  },
  buildInfoPackage := "scala.meta.internal.mtags",
  buildInfoKeys := Seq[BuildInfoKey](
    "scalaCompilerVersion" -> scalaVersion.value
  ),
  Compile / unmanagedSourceDirectories := {
    val current = (Compile / unmanagedSourceDirectories).value
    val base = (Compile / sourceDirectory).value
    val regex = "(\\d+)\\.(\\d+)\\.(\\d+).*".r
    // For scala -2.13.9 we need to have a special Compat.scala
    // For this case filter out `scala-2.13` directory that comes by default
    val scalaVersionsWithSpecialCompat =
      Set("2.13.5", "2.13.6", "2.13.7", "2.13.8")
    if (scalaVersionsWithSpecialCompat(scalaVersion.value))
      current.filter(f => f.getName() != "scala-2.13")
    else
      current
  },
)

lazy val mtags = project
  .settings(
    sharedSettings,
    mtagsSettings,
    moduleName := "mtags",
    projectDependencies := projectDependencies.value,
  )
  .dependsOn(mtagsShared)
  .enablePlugins(BuildInfoPlugin)

lazy val `mtags-java` = project
  .configure(JavaPcSettings.settings(sharedSettings))
  .dependsOn(interfaces, mtagsShared)

lazy val metals = project
  .settings(
    sharedSettings,
    Compile / run / fork := true,
    Compile / run / javaOptions ++= sharedJavaOptions,
    Compile / mainClass := Some("scala.meta.metals.Main"),
    // for Java formatting
    libraryDependencies ++= V.eclipseJdt,
    // As a general rule of thumb, we try to keep Scala dependencies to a minimum.
    libraryDependencies ++= List(
      // =================
      // Java dependencies
      // =================
      // for bloom filters
      V.guava,
      "com.google.code.findbugs" % "jsr305" % "3.0.2",
      "org.scalameta" %% "metaconfig-core" % "0.18.8",
      // for measuring memory footprint
      "org.openjdk.jol" % "jol-core" % "0.17",
      // for file watching
      "com.swoval" % "file-tree-views" % "2.1.12",
      // for http client
      "io.undertow" % "undertow-core" % "2.2.20.Final",
      "org.jboss.xnio" % "xnio-nio" % "3.8.17.Final",
      // for persistent data like "dismissed notification"
      "org.flywaydb" % "flyway-core" % "12.10.0",
      "com.h2database" % "h2" % "2.6.260",
      // for BSP
      "org.scala-sbt.ipcsocket" % "ipcsocket" % "1.8.1",
      "ch.epfl.scala" % "bsp4j" % V.bsp,
      "ch.epfl.scala" %% "bloop-rifle" % V.bloop,
      // for LSP
      V.lsp4j,
      // for DAP
      V.dap4j,
      "ch.epfl.scala" %% "scala-debug-adapter" % V.debugAdapter,
      // for finding paths of global log/cache directories
      "io.get-coursier.util" % "directories" % "0.2.0",
      "io.get-coursier.util" % "directories-jni" % "0.2.0",
      // ==================
      // Scala dependencies
      // ==================
      "org.scalameta" % "mdoc-interfaces" % V.mdoc,
      "org.scalameta" %% "scalafmt-dynamic" % V.scalafmt,
      "ch.epfl.scala" % "scalafix-interfaces" % V.scalafix,
      // For reading classpaths.
      // for fetching ch.epfl.scala:bloop-frontend and other library dependencies
      "io.get-coursier" % "interface" % V.coursierInterfaces,
      // for comparing versions && fetching from sbt maven repository
      "io.get-coursier" %% "coursier" % V.coursier,
      // for logging
      "com.outr" %% "scribe" % V.scribe,
      "com.outr" %% "scribe-file" % V.scribe,
      "com.outr" %% "scribe-slf4j2" % V.scribe, // needed for flyway database migrations
      // for JSON formatted doctor
      "com.lihaoyi" %% "ujson" % "4.4.3",
      // For fetching projects' templates
      "com.lihaoyi" %% "requests" % "0.9.3",
      // for producing SemanticDB from Scala source files, to be sure we want the same version of scalameta
      "org.scalameta" %% "scalameta" % V.semanticdb(scalaVersion.value),
      ("org.scalameta" %% "semanticdb-metap" % V.semanticdb(
        scalaVersion.value
      )).cross(CrossVersion.full),
      "org.scalameta" %% "semanticdb-shared" % V.semanticdb(scalaVersion.value),
      "org.scala-lang.modules" %% "scala-xml" % "2.5.0",
      ("org.virtuslab.scala-cli" % "scala-cli-bsp" % V.scalaCli)
        .exclude("ch.epfl.scala", "bsp4j"),
      // For test frameworks
      "ch.epfl.scala" %% "bloop-config" % V.bloopConfig,
      // For MCP
      "io.modelcontextprotocol.sdk" % "mcp" % V.modelContextProtocol,
      // "io.modelcontextprotocol.sdk" % "mcp-json-jackson3" % V.modelContextProtocol,
      // "com.fasterxml.jackson.core" % "jackson-databind" % "2.22.0",
      "io.undertow" % "undertow-servlet" % "2.3.12.Final",
      // For Twirl
      "org.playframework.twirl" %% "twirl-compiler" % "2.0.9",
    ),
    // Force correct version of json-schema-validator for MCP SDK 2.0
    // dependencyOverrides += "com.networknt" % "json-schema-validator" % "2.0.0",
    buildInfoPackage := "scala.meta.internal.metals",
    buildInfoKeys := Seq[BuildInfoKey](
      "localSnapshotVersion" -> localSnapshotVersion,
      "metalsVersion" -> version.value,
      "mdocVersion" -> V.mdoc,
      "bspVersion" -> V.bsp,
      "sbtVersion" -> V.sbtVersion,
      "bloopVersion" -> V.bloop,
      "bloopConfigVersion" -> V.bloopConfig,
      "bloopNightlyVersion" -> V.bloop,
      "sbtBloopVersion" -> V.sbtBloop,
      "gitter8Version" -> V.gitter8Version,
      "gradleBloopVersion" -> V.gradleBloop,
      "mavenBloopVersion" -> V.mavenBloop,
      "sbt2Version" -> V.sbt2Version,
      "sbtMetalsForSbt20" -> V.sbtMetalsForSbt20,
      "scalametaVersion" -> V.scalameta,
      "semanticdbVersion" -> V.semanticdb(scalaVersion.value),
      "javaSemanticdbVersion" -> V.javaSemanticdb,
      "scalafmtVersion" -> V.scalafmt,
      "scalafixVersion" -> V.scalafix,
      "scalaCliVersion" -> V.scalaCli,
      "millVersion" -> V.mill,
      "debugAdapterVersion" -> V.debugAdapter,
      "sbtJdiToolsVersion" -> V.sbtJdiTools,
      "supportedScalaVersions" -> V.supportedScalaVersions,
      "supportedScala2Versions" -> V.scala2Versions,
      "minimumSupportedSbtVersion" -> V.minimumSupportedSbtVersion,
      "supportedScalaBinaryVersions" -> V.supportedScalaBinaryVersions,
      "nonDeprecatedScalaVersions" -> V.nonDeprecatedScalaVersions,
      "scala212" -> V.scala212,
      "bazelScalaVersion" -> V.bazelScalaVersion,
      "scala213" -> V.scala213,
      "scalaLTS39" -> V.scalaLTS39,
      "scala3" -> V.scala3,
      "latestScala3Next" -> V.latestScala3Next,
      "lastSupportedSemanticdb" -> SemanticDbSupport.last,
    ),
    Compile / resourceGenerators += Def.task {
      val file =
        (Compile / managedResourceDirectories).value.head / "META-INF" / "metals-required-vm-options.txt"
      IO.write(file, sharedJavaOptions.mkString("\n"))
      Seq(file)
    },
  )
  .dependsOn(mtags, `mtags-java`)
  .enablePlugins(BuildInfoPlugin)

lazy val `metals-mcp` = project
  .in(file("metals-mcp"))
  .settings(
    sharedSettings,
    moduleName := "metals-mcp",
    Compile / mainClass := Some("scala.meta.metals.McpMain"),
    Compile / run / javaOptions ++= sharedJavaOptions,
  )
  .dependsOn(metals)

lazy val `sbt-metals` = project
  .settings(
    buildInfoPackage := "scala.meta.internal.sbtmetals",
    buildInfoKeys := Seq[BuildInfoKey](
      "semanticdbVersion" -> V.semanticdb(scalaVersion.value),
      "supportedScala2Versions" -> V.scala2Versions,
      "javaSemanticdbVersion" -> V.javaSemanticdb,
      "lastSupportedSemanticdb" -> SemanticDbSupport.last,
    ),
    scalaVersion := V.scala212,
    crossScalaVersions := Seq(V.scala212, V.scala3ForSBT2),
    scalacOptions ++= crossSetting(
      scalaVersion.value,
      if212 = List("-release", "8"),
    ),
    scriptedLaunchOpts ++= Seq(s"-Dplugin.version=${version.value}"),
    scriptedSbt := (if (scalaBinaryVersion.value == "2.12") "1.13.1"
                    else V.sbt2Version),
    (pluginCrossBuild / sbtVersion) := {
      scalaBinaryVersion.value match {
        case "2.12" => "1.5.8"
        case _ => V.sbt2Version
      }
    },
  )
  .settings(sharedScalacOptions)
  .enablePlugins(BuildInfoPlugin, SbtPlugin)
  .disablePlugins(ScalafixPlugin)

lazy val input = project
  .in(file("tests/input"))
  .settings(
    sharedSettings,
    scalacOptions -= "-Xsource:3",
    publish / skip := true,
    libraryDependencies ++= List(
      // these projects have macro annotations
      "org.scalameta" %% "scalameta" % V.scalameta,
      "io.circe" %% "circe-derivation-annotations" % "0.13.0-M5",
    ),
    scalacOptions ++= Seq("-P:semanticdb:synthetics:on", "-Ymacro-annotations"),
    scalacOptions ~= { options =>
      options.filter(!_.contains("-Wunused"))
    },
  )
  .disablePlugins(ScalafixPlugin)

lazy val input3 = project
  .in(file("tests/input3"))
  .settings(
    sharedSettings,
    scalaVersion := V.scala3,
    Compile / unmanagedSourceDirectories := Seq(
      (input / baseDirectory).value / "src" / "main" / "scala",
      (input / baseDirectory).value / "src" / "main" / "scala-3",
      (input / baseDirectory).value / "src" / "main" / "java",
    ),
    scalaVersion := V.scala3,
    publish / skip := true,
    scalacOptions ~= { options =>
      options.filter(!_.contains("-Wunused"))
    },
  )
  .disablePlugins(ScalafixPlugin)

lazy val testSettings: Seq[Def.Setting[?]] = List(
  Test / parallelExecution := false,
  publish / skip := true,
  fork := true,
  Test / javaOptions ++= sharedJavaOptions,
  testFrameworks := List(TestFrameworks.MUnit),
  Test / testOptions ++= {
    if (isCI) {
      // Enable verbose logging using sbt loggers in CI.
      List(Tests.Argument(TestFrameworks.MUnit, "+l", "--verbose", "-F"))
    } else {
      Nil
    }
  },
)

def runMtagsPublishLocal(
    state: State,
    scalaV: String,
    projectV: String,
): State = {
  val newState = Project
    .extract(state)
    .appendWithSession(
      List(
        mtagsShared / scalaVersion := scalaV,
        mtags / scalaVersion := scalaV,
        ThisBuild / version := projectV,
        ThisBuild / useSuperShell := false,
      ),
      state,
    )
  val (s1, _) = Project
    .extract(newState)
    .runTask(mtagsShared / publishLocal, newState)

  val (s2, _) = Project
    .extract(s1)
    .runTask(mtags / publishLocal, s1)
  s2
}

def crossPublishLocal(scalaV: String) =
  Def.task[Unit] {
    val versionValue = (ThisBuild / version).value
    // Runs `publishLocal` for mtags with `scalaVersion := $scalaV`
    runMtagsPublishLocal(state.value, scalaV, versionValue)
  }

def publishAllMtags(
    all: List[String]
): sbt.Def.Initialize[sbt.Task[Unit]] = {
  all match {
    case Nil =>
      throw new Exception("The Scala versions list cannot be empty")
    case head :: Nil =>
      crossPublishLocal(head)
    case head :: tl =>
      crossPublishLocal(head).dependsOn(publishAllMtags(tl))
  }
}

def publishBinaryMtags =
  Def.sequential(
    interfaces / publishLocal,
    `mtags-java` / publishLocal,
    publishAllMtags(V.quickPublishScalaVersions),
  )

// sbt-metals publish must finish before the session reload inside publishBinaryMtags.
def publishForSlowTests =
  Def.sequential(
    `sbt-metals` / publishLocal,
    publishBinaryMtags,
  )

lazy val mtest = project
  .in(file("tests/mtest"))
  .settings(
    testSettings,
    sharedSettings,
    libraryDependencies ++=
      List(
        "org.scalameta" %% "munit" % {
          if (scalaVersion.value.startsWith("2.11")) "1.0.0-M10"
          else if (scalaVersion.value == "2.13.17") "1.2.1"
          else if (scalaVersion.value == "2.13.16") "1.2.0"
          else if (scalaVersion.value == "2.13.15") "1.0.4"
          else if (scalaVersion.value == "2.13.13") "1.0.0"
          else if (scalaVersion.value == "2.13.12") "1.0.0-M11"
          else V.munit
        },
        "io.get-coursier" % "interface" % V.coursierInterfaces,
      ),
    buildInfoPackage := "tests",
    buildInfoObject := "BuildInfoVersions",
    buildInfoKeys := Seq[BuildInfoKey](
      "scala212" -> V.scala212,
      "scala213" -> V.scala213,
      "scala3" -> V.scala3,
      "scala2Versions" -> V.scala2Versions,
      "scala2Versions" -> V.scala2Versions,
      "scalaVersion" -> scalaVersion.value,
      "kindProjector" -> V.kindProjector,
      "betterMonadicFor" -> V.betterMonadicFor,
      "lastSupportedSemanticdb" -> SemanticDbSupport.last,
    ),
    crossScalaVersions := V.nonDeprecatedScalaVersions,
    Compile / unmanagedSourceDirectories ++= multiScalaDirectories(
      (ThisBuild / baseDirectory).value / "tests" / "mtest",
      scalaVersion.value,
    ),
  )
  .dependsOn(mtags)
  .enablePlugins(BuildInfoPlugin)

lazy val cross = project
  .in(file("tests/cross"))
  .settings(
    testSettings,
    sharedSettings,
    crossScalaVersions := V.nonDeprecatedScalaVersions,
  )
  .dependsOn(mtest)

lazy val javapc = project
  .in(file("tests/javapc"))
  .settings(
    testSettings,
    sharedSettings,
  )
  .dependsOn(mtest, `mtags-java`)

def isInTestShard(
    name: String,
    logger: Logger,
    groups: List[Set[String]],
    logFor: String => Boolean = _ => true,
): Boolean = {
  val groupIndex = groups.indexWhere(group => group(name))
  val shardId = System.getenv("TEST_SHARD")
  if (groupIndex == -1 && logFor(name)) {
    logger.warn(
      s"""|Test is not contained in a shard: $name
          |It will be executed by default in the first shard.
          |Please add it to "project/TestGroups.scala". """.stripMargin
    )
  }
  if (!isCI || shardId == null || shardId.isEmpty()) {
    true
  } else {
    val groupId = Math.max(0, groupIndex) + 1
    shardId.toInt == groupId
  }
}

lazy val metalsDependencies = project
  .in(file("target/.dependencies"))
  .settings(
    publish / skip := true,
    // silent the intransitive dependency warning
    publishMavenStyle := false,
    libraryDependencies ++= List(
      // The dependencies listed below are only listed so Scala Steward
      // will pick them up and update them. They aren't actually used.
      // not available for Scala 2.13.13
      // "org.typelevel" % "kind-projector" % V.kindProjector cross CrossVersion.full,
      "com.olegpy" %% "better-monadic-for" % V.betterMonadicFor,
      ("com.lihaoyi" % "mill-contrib-testng" % V.mill)
        .exclude("com.lihaoyi", "unroll-annotation_3"),
      ("org.virtuslab.scala-cli" % "cli_3" % V.scalaCli).intransitive(),
      ("ch.epfl.scala" % "bloop-maven-plugin" % V.mavenBloop)
        .exclude("com.lihaoyi", "unroll-annotation_2.13"),
      ("ch.epfl.scala" %% "gradle-bloop" % V.gradleBloop)
        .exclude("com.lihaoyi", "unroll-annotation_2.13"),
      "com.sourcegraph" % "semanticdb-java" % V.javaSemanticdb,
      ("org.foundweekends.giter8" %% "giter8" % V.gitter8Version).intransitive(),
    ),
  )
  .disablePlugins(ScalafixPlugin)

lazy val unit = project
  .in(file("tests/unit"))
  .settings(
    testSettings,
    Test / testOptions ++= Seq(
      Tests.Filter(name =>
        isInTestShard(name, sLog.value, TestGroups.testGroups)
      )
    ),
    sharedSettings,
    Test / javaOptions += "-Xmx2G",
    libraryDependencies ++= List(
      "io.get-coursier" %% "coursier" % V.coursier, // for jars
      "org.scalameta" %% "munit" % V.munit,
    ),
    buildInfoPackage := "tests",
    Compile / resourceGenerators += InputProperties
      .resourceGenerator(input, input3),
    Compile / compile := Def.uncached(
      (Compile / compile)
        .dependsOn(
          input / Test / compile,
          input3 / Test / compile,
        )
        .value
    ),
    buildInfoKeys := Seq[BuildInfoKey](
      "sourceroot" -> (ThisBuild / baseDirectory).value,
      "targetDirectory" -> (Test / target).value,
      "testResourceDirectory" -> (Test / resourceDirectory).value,
      "scalaVersion" -> scalaVersion.value,
    ),
  )
  .dependsOn(mtest, metals)
  .enablePlugins(BuildInfoPlugin)

lazy val slow = project
  .in(file("tests/slow"))
  .settings(
    testSettings,
    sharedSettings,
    Test / javaOptions += "-Xmx2G",
    // Only sbt tests are sharded currently
    Test / testOptions ++= Seq(
      Tests.Filter(name =>
        isInTestShard(
          name,
          sLog.value,
          TestGroups.sbtTestGroups,
          logFor = _.startsWith("tests.sbt."),
        )
      )
    ),
    Test / testOnly := (Test / testOnly)
      .dependsOn(publishForSlowTests)
      .evaluated,
    Test / test := (Test / test)
      .dependsOn(publishForSlowTests)
      .evaluated,
  )
  .dependsOn(unit, `metals-mcp`)

lazy val bench = project
  .in(file("metals-bench"))
  .enablePlugins(BuildInfoPlugin)
  .settings(
    sharedSettings,
    run / fork := true,
    publish / skip := true,
    moduleName := "metals-bench",
    buildInfoKeys := Seq[BuildInfoKey](scalaVersion),
    libraryDependencies ++= List(
      ("org.scalameta" % "semanticdb-scalac" % V.semanticdb(
        scalaVersion.value
      )).cross(CrossVersion.full)
    ),
    buildInfoPackage := "bench",
    Jmh / bspEnabled := false,
    Jmh / fork := true,
    Jmh / javaOptions ++= sharedJavaOptions,
  )
  .dependsOn(unit)
  .enablePlugins(JmhPlugin)

lazy val docs = project
  .in(file("metals-docs"))
  .settings(
    sharedSettings,
    publish / skip := true,
    moduleName := "metals-docs",
    mdoc := (Compile / run).evaluated,
    dependencyOverrides += "org.scalameta" %% "metaconfig-core" % "0.18.8",
    buildInfoPackage := "docs",
    buildInfoKeys := Seq[BuildInfoKey](
      "latestReleaseVersion" -> latestReleaseVersion
    ),
  )
  .dependsOn(metals)
  .enablePlugins(DocusaurusPlugin, BuildInfoPlugin)
