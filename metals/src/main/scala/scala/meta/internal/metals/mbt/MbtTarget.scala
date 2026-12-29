package scala.meta.internal.metals.mbt

import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util as ju

import scala.collection.immutable.ArraySeq
import scala.util.Properties

import scala.meta.internal.metals.Directories
import scala.meta.internal.metals.MetalsEnrichments.*
import scala.meta.internal.metals.ScalaVersionSelector
import scala.meta.internal.metals.ScalaVersions
import scala.meta.io.AbsolutePath

import ch.epfl.scala.bsp4j

case class MbtTarget(
    name: String,
    id: bsp4j.BuildTargetIdentifier,
    sources: Seq[String],
    globMatchers: Seq[MbtGlobMatcher],
    scalacOptions: Seq[String],
    javacOptions: Seq[String],
    dependencyModules: Seq[MbtDependencyModule],
    scalaVersion: Option[String] = None,
    javaHome: Option[String] = None,
    dependsOn: Seq[bsp4j.BuildTargetIdentifier] = Nil,
    classDirectories: Seq[String] = Nil,
    projectPath: Option[String] = None,
    configurations: Seq[String] = Nil,
    mainClasses: Seq[MbtMainClass] = Nil,
    uncheckedSources: Seq[String] = Nil,
    testClasses: Seq[MbtTestClass] = Nil,
) {

  // mbt doesn't produce any classfiles
  private def emptyClassDirectory(workspace: AbsolutePath): AbsolutePath = {
    val directory = workspace.resolve(".metals/mbt-out").dealias
    directory.createDirectories()
    directory
  }

  // There can be thousands of targets with hundreds of modules each, so the
  // lists below are array-backed, computed once per target, and only hold
  // references to data owned by the shared `MbtDependencyModule` instances.
  private lazy val classpath: ju.List[String] =
    ArraySeq.from(dependencyModules.flatMap(_.jarUri.map(_.toString))).asJava

  private lazy val dependencySources: ju.List[String] =
    ArraySeq
      .from(dependencyModules.flatMap(_.sourcesURI.map(_.toString)).distinct)
      .asJava

  private lazy val bspDependencyModules: ju.List[bsp4j.DependencyModule] =
    ArraySeq.from(dependencyModules.map(_.asBsp)).asJava

  private def baseDirectory(workspace: AbsolutePath): AbsolutePath =
    workspace

  def isTestTarget: Boolean = {
    name.endsWith(":test")
  }

  def stableSourcePaths(workspace: AbsolutePath): Seq[AbsolutePath] =
    sources.distinct.map(workspace.resolve)

  def containsStableSource(
      workspace: AbsolutePath,
      path: AbsolutePath,
  ): Boolean =
    stableSourcePaths(workspace).exists(path.startWith)

  def resolvedUncheckedSourceDirs(workspace: AbsolutePath): Seq[AbsolutePath] =
    uncheckedSources.map { source =>
      if (source.endsWith(".srcjar")) {
        val srcJar = workspace.resolve(source)
        val relPath = workspace.toNIO.relativize(srcJar.toNIO)
        workspace.resolve(Directories.dependencies).resolveZipPath(relPath)
      } else {
        workspace.resolve(source)
      }
    }

  def containsSource(workspace: AbsolutePath, path: AbsolutePath): Boolean = {
    containsStableSource(workspace, path) ||
    path.toRelativeInside(workspace).exists { relative =>
      globMatchers.exists(_.matcher.matches(relative.toNIO))
    } ||
    resolvedUncheckedSourceDirs(workspace).exists { dir =>
      val dirNio = dir.toNIO
      val dirReal = scala.util.Try(dirNio.toRealPath()).getOrElse(dirNio)
      path.toNIO.startsWith(dirNio) || path.toNIO.startsWith(dirReal)
    }
  }

  def shouldScanGlobDirectory(relativeDirectory: Path): Boolean =
    globMatchers.exists(_.mayContainMatchesIn(relativeDirectory))

  private def scalaBinaryVersion(defaultScalaVersion: String): String =
    ScalaVersions.scalaBinaryVersionFromFullVersion(
      scalaVersion.getOrElse(defaultScalaVersion)
    )

  def buildTarget(
      workspace: AbsolutePath,
      scalaVersionSelector: ScalaVersionSelector,
  ): bsp4j.BuildTarget = {
    val capabilities = new bsp4j.BuildTargetCapabilities
    capabilities.setCanCompile(true)
    capabilities.setCanDebug(true)
    capabilities.setCanRun(true)
    capabilities.setCanTest(true)

    lazy val scalaVersion = this.scalaVersion.getOrElse(
      scalaVersionSelector.fallbackScalaVersion()
    )
    lazy val scalaTarget = new bsp4j.ScalaBuildTarget(
      "org.scala-lang",
      scalaVersion,
      scalaBinaryVersion(scalaVersion),
      bsp4j.ScalaPlatform.JVM,
      ju.Collections.emptyList(),
    )
    val jvmBt = new bsp4j.JvmBuildTarget()
    val javaHomeUri = javaHome
      .map {
        case home if home.startsWith("file://") => home
        case home => Paths.get(home).toUri().toString()
      }
      .getOrElse(Paths.get(Properties.javaHome).toUri().toString())
    jvmBt.setJavaHome(javaHomeUri)
    scalaTarget.setJvmBuildTarget(jvmBt)

    val target = new bsp4j.BuildTarget(
      id,
      ju.Collections.emptyList(),
      List("scala", "java").asJava,
      dependsOn.asJava,
      capabilities,
    )
    target.setDisplayName(name)
    target.setBaseDirectory(baseDirectory(workspace).toURI.toString)
    target.setDataKind("scala")
    target.setData(MbtTarget.toGson(scalaTarget))
    target
  }

  def scalacOptionsItem(workspace: AbsolutePath): bsp4j.ScalacOptionsItem =
    new bsp4j.ScalacOptionsItem(
      id,
      scalacOptions.asJava,
      classpath,
      emptyClassDirectory(workspace).toURI.toString(),
    )

  def javacOptionsItem(workspace: AbsolutePath): bsp4j.JavacOptionsItem =
    new bsp4j.JavacOptionsItem(
      id,
      javacOptions.asJava,
      classpath,
      emptyClassDirectory(workspace).toURI.toString(),
    )

  def runClassDirectories(
      workspace: AbsolutePath,
      buildToolName: String,
      includeTests: Boolean = false,
  ): List[AbsolutePath] = {
    if (classDirectories.nonEmpty) {
      classDirectories.distinct.map(resolveClassDir(workspace, _)).toList
    } else
      MbtTarget.conventionalClassDirectories(
        workspace,
        buildToolName,
        includeTests,
      )
  }

  def primaryClassDirectory(
      workspace: AbsolutePath,
      buildToolName: String,
  ): AbsolutePath = {
    val primary = classDirectories.headOption
    primary
      .map(resolveClassDir(workspace, _))
      .getOrElse(
        MbtTarget
          .conventionalClassDirectories(
            workspace,
            buildToolName,
            isTestTarget,
          )
          .head
      )
  }

  private def resolveClassDir(
      workspace: AbsolutePath,
      raw: String,
  ): AbsolutePath = {
    if (raw.startsWith("file:")) AbsolutePath(Paths.get(URI.create(raw)))
    else {
      val p = Paths.get(raw)
      if (p.isAbsolute) AbsolutePath(p) else workspace.resolve(raw)
    }
  }

  def sourcesItem(
      workspace: AbsolutePath,
      globbedSources: Seq[AbsolutePath] = Nil,
  ): bsp4j.SourcesItem =
    new bsp4j.SourcesItem(
      id,
      (stableSourcePaths(
        workspace
      ) ++ globbedSources ++ resolvedUncheckedSourceDirs(
        workspace
      )).distinct.map { path =>
        new bsp4j.SourceItem(
          path.toURI.toString,
          if (path.isFile) bsp4j.SourceItemKind.FILE
          else bsp4j.SourceItemKind.DIRECTORY,
          false,
        )
      }.asJava,
    )

  def dependencySourcesItem: bsp4j.DependencySourcesItem =
    new bsp4j.DependencySourcesItem(id, dependencySources)

  def dependencyModulesItem: bsp4j.DependencyModulesItem =
    new bsp4j.DependencyModulesItem(id, bspDependencyModules)

}

object MbtTarget {
  private val gson = new com.google.gson.Gson()
  private[mbt] def toGson[T](value: T) =
    gson.toJsonTree(value)

  def conventionalClassDirectories(
      workspace: AbsolutePath,
      buildToolName: String,
      isTest: Boolean = false,
  ): List[AbsolutePath] = {
    val relative = buildToolName match {
      case "maven" =>
        if (isTest) List("target/test-classes")
        else List("target/classes")
      case "gradle" =>
        if (isTest)
          List(
            "build/classes/java/test",
            "build/classes/scala/test",
            "build/resources/test",
          )
        else
          List(
            "build/classes/java/main",
            "build/classes/scala/main",
            "build/resources/main",
          )
      case _ => Nil
    }
    relative
      .map(workspace.resolve)
      .filter(path => Files.isDirectory(path.toNIO))
  }
}
