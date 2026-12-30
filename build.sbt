import scala.collection.mutable
import scala.sys.process._
import Developers._
import Tests._

Global / onChangedBuildSource := ReloadOnSourceChanges

// For testing nightlies
Global / resolvers += "scala-nightlies" at
  "https://repo.scala-lang.org/artifactory/maven-nightlies"

// The OSS version of Metals that this Databricks-internal fork is based on.
// Make sure to bump up this version when we merge with upstream.
val forkBaseVersion = "1.6.9"

val currentVersion = "2.0.0"

def localSnapshotVersion = sys.env.getOrElse(
  "METALS_VERSION",
  s"$currentVersion-${sys.env.getOrElse("METALS_VERSION_SUFFIX", "SNAPSHOT")}",
)
def latestReleaseVersion = forkBaseVersion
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
    javaHome := Some(
      file(sys.env.getOrElse("JAVA_HOME", sys.props("java.home")))
    ),
    // semver does not like "+" in version numbers, especially if there are more than one
    dynverSeparator := "-",
    scalaVersion := V.scala3,
    crossScalaVersions := List(V.scala3),
    organization := "org.scalameta",
    licenses := Seq(
      "Apache-2.0" -> url("http://www.apache.org/licenses/LICENSE-2.0")
    ),
    homepage := Some(url("https://github.com/scalameta/metals")),
    developers := metalsDevs,
    testFrameworks := List(),
    // Sonatype OSSRH was sunset on 2025-06-30, use Central Portal
    resolvers += Resolver.sonatypeCentralSnapshots,
    versionScheme := Some("early-semver"),
    dependencyOverrides += V.guava,
    // faster publishLocal:
    packageDoc / publishArtifact := sys.env.contains("CI"),
    packageSrc / publishArtifact := sys.env.contains("CI"),
    PB.protocVersion := V.protobuf,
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
       |bin/scalafmt --diff --diff-branch "${remote:+$remote/}main-v2"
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
crossScalaVersions := Nil

addCommandAlias("scalafixAll", "all compile:scalafix test:scalafix")
addCommandAlias("scalafixCheck", "; scalafix --check ; test:scalafix --check")
addCommandAlias(
  "downloadDependencies",
  "+publishLocal; metals/runMain scala.meta.metals.DownloadDependencies ",
)

// Modules that are built only with Scala 2.13.
val onScala213 = Seq(
  scalaVersion := V.scala213,
  crossScalaVersions := List(V.scala213),
)

lazy val `maven-metals` = project
  .in(file("maven-metals"))
  .settings(sharedSettings, onScala213)
  .settings(
    moduleName := "metals-maven-plugin",
    crossPaths := false,
    publish / skip := false,
    publishLocal := publishM2.value,
    testFrameworks := List(TestFrameworks.MUnit),
    libraryDependencies ++= List(
      "org.apache.maven" % "maven-core" % "3.9.5" % "provided",
      "org.apache.maven" % "maven-plugin-api" % "3.9.5" % "provided",
      "org.apache.maven.plugin-tools" % "maven-plugin-annotations" % "3.15.1" % "provided",
      "org.apache.maven" % "maven-model" % "3.9.5" % "provided",
      "com.google.code.gson" % "gson" % "2.14.0",
      "org.scalameta" %% "munit" % V.munit % Test,
    ),
    Compile / resourceGenerators += Def.task {
      val template = IO.read(
        (Compile / sourceDirectory).value / "plugin-xml" / "META-INF" / "maven" / "plugin.xml"
      )
      val dest =
        (Compile / resourceManaged).value / "META-INF" / "maven" / "plugin.xml"
      IO.write(
        dest,
        template
          .replace("@@VERSION@@", version.value)
          .replace("@@SCALA_VERSION@@", V.scala213),
      )
      Seq(dest)
    }.taskValue,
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

def crossTestDyn(state: State, scalaV: String): State = {
  val configured = configureMtagsScalaVersionDynamically(state, scalaV)
  val (out, _) =
    Project
      .extract(configured)
      .runTask(cross / Test / test, configured)
  out
}

def crossTestDynOnly(state: State, scalaV: String, testName: String): State = {
  val configured = configureMtagsScalaVersionDynamically(state, scalaV)
  val (out, _) =
    Project
      .extract(configured)
      .runInputTask(cross / Test / testOnly, testName, configured)
  out
}

commands ++= Seq(
  Command.command("save-expect") { s =>
    // Manually clean input because we rely on `unmanagedJars +=` to enable
    // the semanticdb-javac compiler plugin, and it doesn't pick up changes
    // in the plugin codebase otherwise.
    "semanticdb-javac/package" :: "input/clean" :: "input/compile" ::
      "unit/test:runMain tests.SaveExpect" ::
      s
  },
  Command.command("quick-publish-local") { s =>
    val versionValue = Project.extract(s).get(ThisBuild / version)
    val publishMtags = V.quickPublishScalaVersions.foldLeft(s) { case (st, v) =>
      runMtagsPublishLocal(st, v, versionValue)
    }
    "interfaces/publishLocal" ::
      "jsemanticdb/publishLocal" ::
      "turbine/publishLocal" ::
      "maven-metals/publishLocal" ::
      "gradle-extractor/publishLocal" ::
      "semanticdb-javac/publishLocal" ::
      "semanticdb-protoc/publishLocal" ::
      "metals/publishLocal" ::
      "mtags-java/publishLocal" ::
      "mtags-protobuf/publishLocal" ::
      "mtags-kotlin/publishLocal" ::
      publishMtags
  },
  Command.single("test-mtags-dyn") { (s, scalaV) =>
    crossTestDyn(s, scalaV)
  },
)

// -Xlint is unusable because of
// https://github.com/scala/bug/issues/10448
def lintingOptions(scalaVersion: String) = {
  val unused213 = "-Wunused"
  val common = List(
    "-Xsource:3",
    // desugaring of for yield caused pattern var to complain
    // https://github.com/scala/bug/issues/10287
    "-Wconf:msg=in anonymous function is never used:silent",
    // silence unused parameters in mtags in abstract methods
    "-Wconf:src=*.MtagsIndexer.scala&msg=parameter owner in method visitOccurrence:silent",
    "-Wconf:src=*.CompilerWrapper.scala&msg=parameter params in method compiler is never used:silent",
    // silence "The outer reference in this type test cannot be checked at run time."
    "-Wconf:src=.*(CompletionProvider|ArgCompletions|Completions|Keywords|IndentOnPaste).scala&msg=The outer reference:silent",
  )
  crossSetting(
    scalaVersion,
    if213 = unused213 :: common,
    if3 = List(
      "-deprecation", "-feature", "-unchecked", "-Wall",
      "-Wenum-comment-discard", "-Winfer-union", "-Wrecurse-with-default",
      "-Wwrong-arrow",
      // branches that end in a statement of another type are inferred as `Unit | T`
      "-Wconf:msg=(?s)inferred to be union type (Unit \\||.*\\| Unit( \\||\\n)):silent",
      // not fixed yet, see -Wvalue-discard and -Wnonunit-statement
      "-Wconf:id=E175:silent", "-Wconf:id=E176:silent",
      // not fixed yet, see -Wtostring-interpolated
      "-Wconf:id=E209:silent",
      // not fixed yet, see -Wsafe-init
      "-Wconf:msg=(?s).*(transitively initialized|non-initialized|initialization errors).*:silent",
    ),
    if211 = List("-Ywarn-unused-import"),
  )
}

val sharedJavaOptions = Seq(
  "-Djol.magicFieldOffset=true", "-Djol.tryWithSudo=true",
  "-Djdk.attach.allowAttachSelf", "--add-opens=java.base/java.nio=ALL-UNNAMED",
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
  "--add-opens=java.base/sun.nio.ch=ALL-UNNAMED",
  "--add-opens=jdk.compiler/com.sun.tools.javac.code=ALL-UNNAMED",
  "--add-opens=jdk.compiler/com.sun.tools.javac.comp=ALL-UNNAMED",
  "--add-opens=jdk.compiler/com.sun.tools.javac.file=ALL-UNNAMED",
  "--add-opens=jdk.compiler/com.sun.tools.javac.parser=ALL-UNNAMED",
  // Ensure that all JVM-internal logging goes to stderr to avoid breaking the
  // LSP protocol
  "-XX:+DisplayVMOutputToStderr", "-Xlog:disable",
  "-Xlog:all=warning,gc=warning:stderr",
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

// Modules built only on Scala 2.13 (with -Xsource:3) use the Scala 3 import
// syntax, so OrganizeImports must not rewrite `*` / `as` back to `_` / `=>`.
val scala213OnlyScalafix = Seq(
  scalafixConfig := Some(
    (ThisBuild / baseDirectory).value / ".scalafix-scala213.conf"
  )
)

val sharedSettings = sharedScalacOptions ++ List(
  Compile / doc / sources := Seq.empty,
  Compile / resourceGenerators += Def.task {
    val org = organization.value
    val name = moduleName.value
    val ver = version.value
    val f =
      (Compile / resourceManaged).value / "META-INF" / "maven" / org / name / "pom.properties"
    IO.write(f, s"artifactId=$name\ngroupId=$org\nversion=$ver\n")
    Seq(f)
  }.taskValue,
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
  scalacOptions ++= lintingOptions(scalaVersion.value),
)

publish / skip := true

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
      "org.slf4j" % "slf4j-api" % "2.0.16",
      V.lsp4j,
    ),
    javacOptions := Seq("--release", "8"),
    crossVersion := CrossVersion.disabled,
    Compile / doc / javacOptions ++= List(
      "-tag",
      "implNote:a:Implementation Note:",
    ),
  )

lazy val turbine = project
  .in(file("vendor/turbine"))
  .settings(sharedSettings)
  .settings(
    moduleName := "turbine",
    Compile / packageSrc / publishArtifact := true,
    autoScalaLibrary := false,
    crossPaths := false,
    // Must set Java home to fork on compile and see errors in sbt compile
    crossVersion := CrossVersion.disabled,
    Compile / fullClasspath := Nil,
    libraryDependencies ++= List(
      V.guava,
      "com.google.auto.value" % "auto-value" % "1.11.1",
      "com.google.auto.value" % "auto-value-annotations" % "1.11.1",
      "com.google.protobuf" % "protobuf-java" % V.protobuf,
    ),
    Compile / javacOptions ++= Seq(
      "-processor",
      "com.google.auto.value.processor.AutoValueProcessor",
    ),
    (Compile / PB.targets) :=
      Seq(PB.gens.java(V.protobuf) -> (Compile / sourceManaged).value),
  )
lazy val jsemanticdb = project
  .in(file("jsemanticdb"))
  .settings(sharedSettings)
  .settings(
    moduleName := "jsemanticdb",
    Compile / packageSrc / publishArtifact := true,
    autoScalaLibrary := false,
    crossPaths := false,
    // Must set Java home to fork on compile and see errors in sbt compile
    crossVersion := CrossVersion.disabled,
    Compile / fullClasspath := Nil,
    libraryDependencies ++= List(
      "org.slf4j" % "slf4j-api" % "1.7.36",
      "com.google.protobuf" % "protobuf-java-util" % V.protobuf,
      "com.google.protobuf" % "protobuf-java" % V.protobuf,
    ),
    (Compile / PB.targets) :=
      Seq(PB.gens.java(V.protobuf) -> (Compile / sourceManaged).value),
  )

lazy val mtagsShared = project
  .in(file("mtags-shared"))
  .settings(sharedSettings, onScala213)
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
    libraryDependencies ++= pprintDebuggingDependency,
    Compile / packageSrc / publishArtifact := true,
    libraryDependencies ++= List(
      "com.google.protobuf" % "protobuf-java-util" % V.protobuf,
      "com.google.protobuf" % "protobuf-java" % V.protobuf,
      V.guava,
      "io.get-coursier" % "interface" % V.coursierInterfaces,
      "org.lz4" % "lz4-java" % "1.8.1",
      "org.slf4j" % "slf4j-api" % "1.7.36",
    ),
    libraryDependencies ++= {
      if (isCI) Nil
      // NOTE(olafur) pprint is indispensable for me while developing, I can't
      // use println anymore for debugging because pprint.log is 100 times better.
      else List("com.lihaoyi" %% "pprint" % V.pprint)
    },
    (Compile / PB.targets) :=
      Seq(PB.gens.java(V.protobuf) -> (Compile / sourceManaged).value),
  )
  .dependsOn(interfaces, jsemanticdb)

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
    "org.ow2.asm" % "asm" % "9.9",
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
  libraryDependencies ++= pprintDebuggingDependency,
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

val pprintDebuggingDependency: List[ModuleID] =
  if (isCI) Nil
  // NOTE(olafur) pprint is indispensable for me while developing, I can't
  // use println anymore for debugging because pprint.log is 100 times better.
  else List("com.lihaoyi" %% "pprint" % V.pprint)

lazy val mtags = project
  .settings(
    sharedSettings,
    onScala213,
    mtagsSettings,
    moduleName := "mtags",
    projectDependencies := projectDependencies.value,
  )
  .dependsOn(mtagsShared, `semanticdb-protoc`)
  .enablePlugins(BuildInfoPlugin)

val toolchainJavaOptions = List(
  "--add-modules",
  "jdk.compiler",
) ++ sharedJavaOptions.filter(_.startsWith("--add-exports="))
lazy val `java-header-compiler` = project
  .settings(
    moduleName := "java-header-compiler",
    autoScalaLibrary := false,
    crossPaths := false,
    // Must set Java home to fork on compile and see errors in sbt compile
    crossVersion := CrossVersion.disabled,
    Compile / fullClasspath := Nil,
    // For some reason, need the same options for java and javac to pass compilation
    Compile / javaOptions ++= toolchainJavaOptions,
    Compile / javacOptions ++= toolchainJavaOptions,
    Compile / packageBin / mappings ++= {
      // Add the META-INF/services/com.sun.source.util.Plugin file to the JAR only
      // during packaging to avoid errors during incremental compilation where
      // resources are added to the compile-classpath causing javac to fail because
      // the plugin itself is not compiled yet. Adding -proc:none didn't help.
      val resourceDir = (Compile / sourceDirectory).value / "resources-packaged"
      (resourceDir.allPaths.get() pair Path.relativeTo(resourceDir)).map {
        case (file, path) => file -> path
      }
    },
  )
  .disablePlugins(ScalafixPlugin)
  // For some strange reason, it fails to build because it's missing
  // --add-export options
  .disablePlugins(BloopPlugin)

lazy val `semanticdb-javac` = project
  .settings(
    moduleName := "semanticdb-javac",
    autoScalaLibrary := false,
    crossPaths := false,
    // Must set Java home to fork on compile and see errors in sbt compile
    crossVersion := CrossVersion.disabled,
    Compile / fullClasspath := Nil,
    // For some reason, need the same options for java and javac to pass compilation
    Compile / javaOptions ++= toolchainJavaOptions,
    Compile / javacOptions ++= toolchainJavaOptions,
    Compile / packageBin / mappings ++= {
      // Add the META-INF/services/com.sun.source.util.Plugin file to the JAR only
      // during packaging to avoid errors during incremental compilation where
      // resources are added to the compile-classpath causing javac to fail because
      // the plugin itself is not compiled yet. Adding -proc:none didn't help.
      val resourceDir = (Compile / sourceDirectory).value / "resources-packaged"
      (resourceDir.allPaths.get() pair Path.relativeTo(resourceDir)).map {
        case (file, path) => file -> path
      }
    },
  )
  .dependsOn(jsemanticdb)
  .disablePlugins(ScalafixPlugin)

lazy val `mtags-java` = project
  .settings(
    libraryDependencies ++= pprintDebuggingDependency,
    Compile / javaOptions ++= toolchainJavaOptions,
    Compile / javacOptions ++= toolchainJavaOptions,
    Compile / javacOptions ++= sharedJavaOptions.map(o => s"-J$o"),
    Compile / javacOptions ++= List("-Xlint:deprecation"),
  )
  .configure(JavaPcSettings.settings(sharedSettings))
  .settings(onScala213)
  .dependsOn(interfaces, mtagsShared, `semanticdb-javac`, turbine)

lazy val `semanticdb-protoc` = project
  .settings(
    moduleName := "semanticdb-protoc",
    autoScalaLibrary := false,
    crossPaths := false,
    crossVersion := CrossVersion.disabled,
    Compile / fullClasspath := Nil,
    Compile / doc / sources := Seq.empty,
    libraryDependencies ++= List(
      V.guava,
      "com.google.protobuf" % "protobuf-java" % V.protobuf,
    ),
  )
  .dependsOn(jsemanticdb)
  .disablePlugins(ScalafixPlugin)

lazy val `mtags-protobuf` = project
  .settings(
    sharedSettings,
    onScala213,
    libraryDependencies ++= pprintDebuggingDependency,
    libraryDependencies +=
      "org.scalameta" %% "scalameta" % V.semanticdb(scalaVersion.value),
  )
  .dependsOn(interfaces, mtagsShared, `semanticdb-protoc`)

lazy val `mtags-kotlin` = project
  .settings(
    sharedSettings,
    scalaVersion := V.scala213,
    crossScalaVersions := Seq(V.scala213),
    libraryDependencies ++= List(
      // A single jar with the Analysis API, the Kotlin compiler and the
      // IntelliJ classes it needs; its POM lists no dependencies.
      "org.jetbrains.dokka" % "analysis-kotlin-symbols" % V.kotlinAnalysisApi,
      "org.jetbrains.kotlin" % "kotlin-stdlib" % V.kotlin,
      "org.jetbrains.kotlin" % "kotlin-reflect" % V.kotlin,
      "org.jetbrains.kotlinx" % "kotlinx-coroutines-core-jvm" % V.kotlinxCoroutines,
    ),
  )
  .dependsOn(interfaces, mtagsShared)

lazy val `gradle-extractor` = project
  .settings(scala213OnlyScalafix)
  .in(file("gradle-extractor"))
  .settings(sharedSettings)
  .settings(
    moduleName := "gradle-extractor",
    scalaVersion := V.scala213,
    crossScalaVersions := Seq(V.scala213),
    resolvers += "Gradle Releases" at "https://repo.gradle.org/gradle/libs-releases",
    libraryDependencies ++= Seq(
      "org.gradle" % "gradle-tooling-api" % V.gradleToolingApi,
      "com.lihaoyi" %% "upickle" % "4.3.2",
      "org.scalameta" %% "munit" % V.munit % Test,
      "com.outr" %% "scribe" % V.scribe(scalaVersion.value),
      "com.outr" %% "scribe-slf4j2" % V.scribe(scalaVersion.value),
    ),
    testFrameworks := List(TestFrameworks.MUnit),
  )
  .settings(sharedScalacOptions)
  .dependsOn(interfaces)

// TODO: remove together with the 2.13 pins below once mtags is migrated to Scala 3.
// mtags contains the nsc-based presentation compiler, so it stays on 2.13.
val mtagsFrom213 = Seq(
  projectDependencies := {
    val deps = projectDependencies.value
    if (!isScala3(CrossVersion.partialVersion(scalaVersion.value))) deps
    else
      deps.map { m =>
        if (m.name == "mtags")
          m.withCrossVersion(CrossVersion.constant(V.scala213))
        else if (m.name.startsWith("mtags"))
          m.withCrossVersion(CrossVersion.for3Use2_13)
        else m
      }
  }
)

val scala3With213Mtags = mtagsFrom213 ++ Seq(
  libraryDependencies := {
    val deps = libraryDependencies.value
    if (!isScala3(CrossVersion.partialVersion(scalaVersion.value))) deps
    else
      deps.map { m =>
        // scribe relies on `sourcecode` macros, which only expand in Scala 3 if the `_3` artifacts are used
        if (
          m.crossVersion == CrossVersion.binary && m.organization != "org.scala-lang" && m.organization != "com.outr" && m.name != "munit"
        )
          m.withCrossVersion(CrossVersion.for3Use2_13)
        else m
      } :+ ("com.lihaoyi" %% "fansi" % "0.5.1")
  },
  // avoid clashes with the `_3` artifacts pulled in by scribe
  excludeDependencies ++= {
    if (!isScala3(CrossVersion.partialVersion(scalaVersion.value))) Nil
    else
      // on CI pprint_3 is not on the classpath, so mdoc needs its own pprint_2.13
      (if (isCI) Nil
       else Seq(ExclusionRule("com.lihaoyi", "pprint_2.13"))) ++ Seq(
        ExclusionRule("com.lihaoyi", "sourcecode_2.13"),
        ExclusionRule("com.lihaoyi", "fansi_2.13"),
        ExclusionRule("org.scala-lang.modules", "scala-collection-compat_2.13"),
        ExclusionRule("com.outr", "scribe_2.13"),
        ExclusionRule("com.outr", "scribe-slf4j2_2.13"),
        ExclusionRule("com.outr", "moduload_2.13"),
        ExclusionRule("com.outr", "perfolation_2.13"),
        ExclusionRule("org.scalameta", "munit_2.13"),
        ExclusionRule("org.scalameta", "munit-diff_2.13"),
        ExclusionRule("io.github.cquiroz", "scala-java-time_2.13"),
        ExclusionRule("io.github.cquiroz", "scala-java-time-tzdb_2.13"),
      )
  },
)

lazy val metals = project
  .settings(scala213OnlyScalafix)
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
      "com.google.code.findbugs" % "jsr305" % "3.0.2", // for nullability annotations
      V.guava,
      "org.slf4j" % "slf4j-api" % "1.7.36",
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
      "com.h2database" % "h2" % "2.5.250",
      // for BSP
      "org.scala-sbt.ipcsocket" % "ipcsocket" % "1.8.0",
      "ch.epfl.scala" % "bsp4j" % V.bsp,
      "ch.epfl.scala" %% "bloop-rifle" % V.bloop,
      // for LSP
      V.lsp4j,
      // for DAP
      V.dap4j,
      "ch.epfl.scala" %% "scala-debug-adapter" % V.debugAdapter,
      // for finding paths of global log/cache directories
      "io.get-coursier.util" % "directories" % "0.1.4",
      "io.get-coursier.util" % "directories-jni" % "0.1.4",
      // for decompiling Java code
      "org.benf" % "cfr" % "0.152",

      // ==============================================
      // Databricks dependencies for inlined telemetry.
      // These should not get upstreamed.
      // ==============================================
      "com.lihaoyi" %% "os-lib" % "0.11.5",
      "com.lihaoyi" %% "upickle" % "4.3.2",
      "com.lihaoyi" %% "requests" % "0.9.0",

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
      )).cross(CrossVersion.constant(V.scala213)),
      "org.scalameta" %% "semanticdb-shared" % V.semanticdb(scalaVersion.value),
      "org.scala-lang.modules" %% "scala-xml" % "2.5.0",
      ("org.virtuslab.scala-cli" % "scala-cli-bsp" % V.scalaCli)
        .exclude("ch.epfl.scala", "bsp4j"),
      "com.google.googlejavaformat" % "google-java-format" % "1.28.0",
      // For test frameworks
      "ch.epfl.scala" %% "bloop-config" % V.bloopConfig,
      // For MCP
      "io.modelcontextprotocol.sdk" % "mcp" % V.modelContextProtocol,
      "io.undertow" % "undertow-servlet" % "2.3.12.Final",
      // For Twirl
      "org.playframework.twirl" %% "twirl-compiler" % "2.0.9",
    ),
    Compile / resourceGenerators += packageJavaHeaderCompiler,
    Compile / resourceGenerators += Def.task {
      val file =
        (Compile / managedResourceDirectories).value.head / "META-INF" / "metals-required-vm-options.txt"
      IO.write(file, sharedJavaOptions.mkString("\n"))
      Seq(file)
    },
    buildInfoPackage := "scala.meta.internal.metals",
    buildInfoKeys := Seq[BuildInfoKey](
      "localSnapshotVersion" -> localSnapshotVersion,
      "metalsVersion" -> version.value,
      // Databricks-only: Use the latest matching OSS sbt-metals version. Our
      // internal release of sbt-metals is never going to work out of the box
      // without adding the s3 resolver to sbt's classpath. It's much simpler to
      // just use an older sbt-metals instead.
      "sbtMetalsVersion" -> forkBaseVersion,
      "mdocVersion" -> V.mdoc,
      "bspVersion" -> V.bsp,
      "sbtVersion" -> sbtVersion.value,
      "bloopVersion" -> V.bloop,
      "bloopConfigVersion" -> V.bloopConfig,
      "bloopNightlyVersion" -> V.bloop,
      "sbtBloopVersion" -> V.sbtBloop,
      "gitter8Version" -> V.gitter8Version,
      "gradleBloopVersion" -> V.gradleBloop,
      "mavenBloopVersion" -> V.mavenBloop,
      "metalsMavenPluginVersion" -> version.value,
      "sbt2Version" -> V.sbt2Version,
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
      "minimumSupportedSbtVersion" -> V.minimumSupportedSbtVersion,
      "supportedScalaBinaryVersions" -> V.supportedScalaBinaryVersions,
      "scala212" -> V.scala212,
      "bazelScalaVersion" -> V.bazelScalaVersion,
      "scala213" -> V.scala213,
      "scala3" -> V.scala3,
      "latestScala3Next" -> V.latestScala3Next,
      "lastSupportedSemanticdb" -> SemanticDbSupport.last,
    ),
  )
  .settings(scala3With213Mtags)
  .dependsOn(mtags, `mtags-java`, `mtags-protobuf`)
  .enablePlugins(BuildInfoPlugin)

lazy val `metals-mcp` = project
  .settings(scala213OnlyScalafix)
  .in(file("metals-mcp"))
  .settings(
    sharedSettings,
    moduleName := "metals-mcp",
    Compile / mainClass := Some("scala.meta.metals.McpMain"),
    Compile / run / javaOptions ++= sharedJavaOptions,
    scala3With213Mtags,
  )
  .dependsOn(metals)

lazy val `sbt-metals` = project
  .settings(
    buildInfoPackage := "scala.meta.internal.sbtmetals",
    buildInfoKeys := Seq[BuildInfoKey](
      "semanticdbVersion" -> V.semanticdb(scalaVersion.value),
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
    onScala213,
    scalacOptions -= "-Xsource:3",
    publish / skip := true,
    // Kotlin test inputs for KotlinMtags; sbt compiles only .scala and .java files.
    Compile / unmanagedSourceDirectories += (Compile / sourceDirectory).value / "kotlin",
    Compile / unmanagedJars ++= List(
      // Normally, we would be able to `.dependsOn(semanticdb-javac)`, but it
      // doesn't work because the project doesn't have a normal resource file
      // META-INF/services/com.sun.source.util.Plugin, we add it only during `package`
      // to work around a limitation in zinc incremental compilation where javac crashes
      // when compiling the semanticdb-javac project with the plugin itself.
      (`semanticdb-javac` / Compile / Keys.`package`).value
    ),
    libraryDependencies ++= List(
      "org.slf4j" % "slf4j-api" % "1.7.36",
      // these projects have macro annotations
      "org.scalameta" %% "scalameta" % V.scalameta,
      "io.circe" %% "circe-derivation-annotations" % "0.13.0-M5",
    ),
    javacOptions += s"-Xplugin:MetalsSemanticdb -sourceroot:${(ThisBuild / baseDirectory).value} -targetroot:${(Compile / classDirectory).value}",
    scalacOptions ++= Seq("-P:semanticdb:synthetics:on", "-Ymacro-annotations"),
    scalacOptions ~= { options =>
      options.filter(!_.contains("-Wunused"))
    },
  )
  .dependsOn(jsemanticdb)
  .disablePlugins(ScalafixPlugin)

lazy val input3 = project
  .in(file("tests/input3"))
  .settings(
    sharedSettings,
    scalaVersion := V.scala3,
    target := (ThisBuild / baseDirectory).value / "tests" / "input" / "target" / "target3",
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
    // the fixtures are compared against expect files, so their syntax must not change
    scalacOptions += "-Wconf:any:silent",
  )
  .disablePlugins(ScalafixPlugin)

lazy val testSettings: Seq[Def.Setting[_]] = List(
  Test / parallelExecution := false,
  publish / skip := true,
  fork := true,
  testFrameworks := List(TestFrameworks.MUnit),
  Test / testOptions += Tests.Argument(TestFrameworks.MUnit, "--log=failure"),
  Test / testOptions ++= {
    if (isCI) {
      // Enable verbose logging using sbt loggers in CI.
      List(Tests.Argument(TestFrameworks.MUnit, "+l", "--verbose", "-F"))
    } else {
      Nil
    }
  },
  Test / javaOptions ++= toolchainJavaOptions,
  Test / javaOptions ++= sharedJavaOptions,
  Test / javaOptions ++= Seq(
    "-XX:-OmitStackTraceInFastThrow", "-Dmetals.telemetry=disabled",
    "-Dmetals.env=testing", "-XX:+HeapDumpOnOutOfMemoryError",
    "-XX:+ExitOnOutOfMemoryError",
  ),
  // GitHub-hosted runners have 16GB of RAM shared with sbt and Bloop. With a
  // 16GB test heap the runner swaps until the job times out instead of
  // failing fast with a heap dump.
  Test / javaOptions += (if (isCI) "-Xmx8G" else "-Xmx16G"),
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

def runMtagsPublishGhPackages(
    state: State,
    scalaV: String,
): State = {
  val newState = Project
    .extract(state)
    .appendWithSession(
      List(
        mtagsShared / scalaVersion := scalaV,
        mtags / scalaVersion := scalaV,
        ThisBuild / useSuperShell := false,
      ),
      state,
    )
  val (s1, _) = Project
    .extract(newState)
    .runTask(mtagsShared / publish, newState)

  val (s2, _) = Project
    .extract(s1)
    .runTask(mtags / publish, s1)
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
  (interfaces / publishLocal)
    .dependsOn(
      `mtags-java` / publishLocal,
      publishAllMtags(V.quickPublishScalaVersions),
    )

lazy val mtest = project
  .in(file("tests/mtest"))
  .settings(
    // these modules are also built for Scala 2.12/2.13, where only the old syntax compiles
    scalacOptions ++= crossSetting(
      scalaVersion.value,
      if3 = List(
        "-Wconf:msg=no longer supported for vararg splices:silent",
        "-Wconf:msg=is deprecated for wildcard arguments of types:silent",
      ),
    ),
    testSettings,
    sharedSettings,
    libraryDependencies ++=
      List(
        "org.scalameta" %% "munit" % {
          if (scalaVersion.value.startsWith("2.11")) "1.0.0-M10"
          else if (scalaVersion.value == "2.13.17") "1.2.1"
          else if (scalaVersion.value == "2.13.16") "1.2.0"
          else if (scalaVersion.value == "2.13.15") "1.0.4"
          else V.munit
        },
        "com.outr" %% "scribe" % V.scribe(scalaVersion.value),
        "com.outr" %% "scribe-slf4j2" % V.scribe(scalaVersion.value),
        "io.get-coursier" % "interface" % V.coursierInterfaces,
      ),
    buildInfoPackage := "tests",
    buildInfoObject := "BuildInfoVersions",
    buildInfoKeys := Seq[BuildInfoKey](
      "scala212" -> V.scala212,
      "scala213" -> V.scala213,
      "scala3" -> V.scala3,
      "scalaVersion" -> {
        if (isScala3(CrossVersion.partialVersion(scalaVersion.value)))
          V.scala213
        else scalaVersion.value
      },
      "kindProjector" -> V.kindProjector,
      "betterMonadicFor" -> V.betterMonadicFor,
      "lastSupportedSemanticdb" -> SemanticDbSupport.last,
      "protobufVersion" -> V.protobuf,
    ),
    crossScalaVersions := V.supportedScalaVersions,
    Compile / unmanagedSourceDirectories ++= multiScalaDirectories(
      (ThisBuild / baseDirectory).value / "tests" / "mtest",
      scalaVersion.value,
    ),
  )
  .settings(scala3With213Mtags)
  .dependsOn(mtags, `semanticdb-javac`)
  .enablePlugins(BuildInfoPlugin)

lazy val cross = project
  .in(file("tests/cross"))
  .settings(
    // these modules are also built for Scala 2.12/2.13, where only the old syntax compiles
    scalacOptions ++= crossSetting(
      scalaVersion.value,
      if3 = List(
        "-Wconf:msg=no longer supported for vararg splices:silent",
        "-Wconf:msg=is deprecated for wildcard arguments of types:silent",
      ),
    ),
    testSettings,
    sharedSettings,
    crossScalaVersions := V.supportedScalaVersions,
    scala3With213Mtags,
  )
  .dependsOn(mtest)

// This plugin is ~5kb with no external dependencies. It only uses javac APIs to
// wipe out method bodies and field initializers.
lazy val packageJavaHeaderCompiler = Def.task {
  val javaHeaderCompilerJar =
    (`java-header-compiler` / Compile / Keys.`package`).value
  val file =
    (Compile / managedResourceDirectories).value.head / "java-header-compiler.jar"
  IO.copyFile(javaHeaderCompilerJar, file)
  Seq(file)
}

lazy val javapc = project
  .in(file("tests/javapc"))
  .settings(
    testSettings,
    sharedSettings,
    libraryDependencies ++= List(
      "com.outr" %% "scribe" % V.scribe,
      "com.outr" %% "scribe-slf4j2" % V.scribe,
    ),
    Compile / resourceGenerators += packageJavaHeaderCompiler,
    scala3With213Mtags,
  )
  .dependsOn(mtest, `mtags-java`)

lazy val kotlinpc = project
  .in(file("tests/kotlinpc"))
  .settings(
    testSettings,
    sharedSettings,
    scala3With213Mtags,
  )
  .dependsOn(mtest, `mtags-kotlin`)

lazy val protopc = project
  .in(file("tests/protopc"))
  .settings(
    testSettings,
    sharedSettings,
    libraryDependencies ++= List(
      "com.outr" %% "scribe" % V.scribe,
      "com.outr" %% "scribe-slf4j2" % V.scribe,
    ),
    scala3With213Mtags,
  )
  .dependsOn(mtest, `mtags-protobuf`)

/**
 * Selects the suites to run in the current CI shard.
 *
 * Suites are assigned round-robin over their sorted names, so every shard
 * gets the same number of suites (±1) and suites from the same package, which
 * tend to have similar cost, are spread across shards.
 */
def testShardFilter(testNames: Seq[String]): Seq[TestOption] = {
  (
    Option(System.getenv("TEST_SHARD_COUNT")),
    Option(System.getenv("TEST_SHARD")),
  ) match {
    case (Some(shardCount), Some(oneBasedTestShard)) =>
      val testShard = oneBasedTestShard.toInt - 1
      val count = shardCount.toInt
      val selected = testNames.sorted.zipWithIndex.collect {
        case (name, index) if index % count == testShard => name
      }.toSet
      Seq(Tests.Filter(selected))
    case _ =>
      if (isCI) {
        throw new Exception(
          s"TEST_SHARD_COUNT and TEST_SHARD must be set when running in CI."
        )
      }
      Nil
  }
}

lazy val metalsDependencies = project
  .in(file("target/.dependencies"))
  .settings(
    onScala213,
    publish / skip := true,
    // silent the intransitive dependency warning
    publishMavenStyle := false,
    libraryDependencies ++= List(
      // The dependencies listed below are only listed so Scala Steward
      // will pick them up and update them. They aren't actually used.
      // not available for Scala 2.13.13
      // "org.typelevel" % "kind-projector" % V.kindProjector cross CrossVersion.full,
      "com.olegpy" %% "better-monadic-for" % V.betterMonadicFor,
      "com.lihaoyi" % "mill-contrib-testng" % V.mill intransitive (),
      "org.virtuslab.scala-cli" % "cli_3" % V.scalaCli intransitive (),
      ("ch.epfl.scala" % "bloop-maven-plugin" % V.mavenBloop)
        .exclude("com.lihaoyi", "unroll-annotation_2.13"),
      ("ch.epfl.scala" %% "gradle-bloop" % V.gradleBloop)
        .exclude("com.lihaoyi", "unroll-annotation_2.13"),
      "com.sourcegraph" % "semanticdb-java" % V.javaSemanticdb,
      ("org.foundweekends.giter8" %% "giter8" % V.gitter8Version).intransitive(),
    ),
  )
  .disablePlugins(ScalafixPlugin)

// The interface of the compiler of Bill, shared by the classloaders of Bill and of the compiler
lazy val `bill-api` = project
  .in(file("tests/bill-api"))
  .settings(
    publish / skip := true,
    autoScalaLibrary := false,
    crossPaths := false,
    javacOptions := Seq("--release", "17"),
  )
  .disablePlugins(ScalafixPlugin)

// The Scala 2.13 compiler that Bill uses, loaded in its own classloader
lazy val `bill-compiler` = project
  .in(file("tests/bill-compiler"))
  .settings(
    onScala213,
    publish / skip := true,
    libraryDependencies +=
      "org.scala-lang" % "scala-compiler" % V.scala213,
  )
  .dependsOn(`bill-api`)
  .disablePlugins(ScalafixPlugin)

lazy val kotlinPcClasspath =
  taskKey[String]("Classpath of the Kotlin presentation compiler, for tests")

lazy val unit = project
  .settings(scala213OnlyScalafix)
  .in(file("tests/unit"))
  .settings(
    // Scalafix scans the test classes, which would otherwise be copied
    // concurrently, see the `.tmp` files of the atomic copy.
    Test / scalafix :=
      (Test / scalafix).dependsOn(Test / copyResources).evaluated,
    testSettings,
    Test / testOptions ++= testShardFilter((Test / definedTestNames).value),
    sharedSettings,
    libraryDependencies ++= List(
      "io.get-coursier" %% "coursier" % V.coursier, // for jars
      "org.scalameta" %% "munit" % V.munit,
    ),
    scala3With213Mtags,
    buildInfoPackage := "tests",
    Compile / resourceGenerators += InputProperties
      .resourceGenerator(input, input3),
    Compile / compile := (Compile / compile)
      .dependsOn(
        input / Test / compile,
        input3 / Test / compile,
      )
      .value,
    buildInfoKeys := Seq[BuildInfoKey](
      "sourceroot" -> (ThisBuild / baseDirectory).value,
      "targetDirectory" -> (Test / target).value,
      "testResourceDirectory" -> (Test / resourceDirectory).value,
      "scalaVersion" -> V.scala213,
      // the tests run against mtags from the current sources, not a published one
      BuildInfoKey.map(mtags / Runtime / fullClasspathAsJars) {
        case (_, jars) =>
          "mtagsClasspath" -> jars.map(_.data)
      },
      BuildInfoKey.map(`bill-compiler` / Runtime / fullClasspathAsJars) {
        case (_, jars) =>
          "billCompilerClasspath" -> jars.map(_.data)
      },
      kotlinPcClasspath,
    ),
    kotlinPcClasspath := (`mtags-kotlin` / Compile / fullClasspath).value
      .map(_.data)
      .mkString(java.io.File.pathSeparator),
  )
  .dependsOn(mtest, metals, `bill-api`)
  .enablePlugins(BuildInfoPlugin)

lazy val slow = project
  .settings(scala213OnlyScalafix)
  .in(file("tests/slow"))
  .settings(
    testSettings,
    sharedSettings,
    Test / testOnly := (Test / testOnly)
      .dependsOn(
        `maven-metals` / publishLocal,
        `sbt-metals` / publishLocal,
        `gradle-extractor` / publishLocal,
        publishBinaryMtags,
      )
      .evaluated,
    Test / test := (Test / test)
      .dependsOn(
        `sbt-metals` / publishLocal,
        `maven-metals` / publishLocal,
        `gradle-extractor` / publishLocal,
        publishBinaryMtags,
      )
      .value,
  )
  .settings(scala3With213Mtags)
  .dependsOn(unit, `metals-mcp`)

lazy val bench = project
  .in(file("metals-bench"))
  .enablePlugins(BuildInfoPlugin)
  .settings(
    sharedSettings,
    scala3With213Mtags,
    run / fork := true,
    publish / skip := true,
    moduleName := "metals-bench",
    buildInfoKeys := Seq[BuildInfoKey](scalaVersion),
    buildInfoPackage := "bench",
    libraryDependencies ++= List(
      "tools.profiler" % "async-profiler" % "4.2",
      "tools.profiler" % "jfr-converter" % "4.2",
    ),
    Jmh / bspEnabled := false,
    Jmh / fork := true,
    Jmh / javaOptions ++= sharedJavaOptions,
    Jmh / javaOptions +=
      s"-Dmetals.jfr.dir=${(ThisBuild / baseDirectory).value / "target"}",
  )
  .dependsOn(unit)
  .enablePlugins(JmhPlugin)

lazy val docs = project
  .in(file("metals-docs"))
  .settings(
    sharedSettings,
    publish / skip := true,
    moduleName := "metals-docs",
    scala3With213Mtags,
    scala213OnlyScalafix,
    mdoc := (Compile / run).evaluated,
    dependencyOverrides += "org.scalameta" %% "metaconfig-core" % "0.18.8",
    buildInfoPackage := "docs",
    buildInfoKeys := Seq[BuildInfoKey](
      "latestReleaseVersion" -> latestReleaseVersion
    ),
  )
  .dependsOn(metals)
  .enablePlugins(DocusaurusPlugin, BuildInfoPlugin)
