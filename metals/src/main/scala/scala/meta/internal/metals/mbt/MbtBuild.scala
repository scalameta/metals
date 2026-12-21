package scala.meta.internal.metals.mbt

import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util as ju
import javax.annotation.Nullable

import scala.collection.immutable.ArraySeq

import scala.meta.internal.metals.MetalsEnrichments.*
import scala.meta.io.AbsolutePath

import ch.epfl.scala.bsp4j
import com.google.common.hash.HashCode
import com.google.common.hash.Hashing

case class MbtBuild(
    @Nullable dependencyModules: ju.List[MbtDependencyModule],
    @Nullable namespaces: ju.Map[String, MbtNamespace],
    @Nullable uncheckedSources: ju.List[String],
) {

  def getDependencyModules(): ju.List[MbtDependencyModule] =
    Option(this.dependencyModules).getOrElse(ju.Collections.emptyList())

  def getNamespaces: ju.Map[String, MbtNamespace] =
    Option(this.namespaces).getOrElse(ju.Collections.emptyMap())

  def getUncheckedSources: ju.List[String] = {
    val topLevel =
      Option(this.uncheckedSources)
        .getOrElse(ju.Collections.emptyList())
        .asScala
    val fromNamespaces =
      getNamespaces.values.asScala.flatMap(_.getUncheckedSources.asScala)
    (topLevel ++ fromNamespaces).distinct.asJava
  }

  def isEmpty: Boolean =
    Option(this.dependencyModules).forall(_.isEmpty) &&
      Option(this.namespaces).forall(_.isEmpty) &&
      Option(this.uncheckedSources).forall(_.isEmpty)

  def asBspModules: bsp4j.DependencyModulesResult =
    new bsp4j.DependencyModulesResult(
      mbtTargets
        .filter(_.dependencyModules.nonEmpty)
        .map(_.dependencyModulesItem)
        .asJava
    )

  /**
   * Derived BSP targets for this build. Cached because construction logs
   * missing-module warnings and is invoked from hot paths (test class
   * lookup, BSP requests).
   */
  def mbtTargets: Seq[MbtTarget] =
    if (getNamespaces.isEmpty) {
      Option
        .when(!getDependencyModules().isEmpty) {
          MbtTarget(
            name = MbtBuild.LegacyTargetName,
            id = new bsp4j.BuildTargetIdentifier(MbtBuild.LegacyTargetName),
            sources = Nil,
            globMatchers = Nil,
            scalacOptions = Nil,
            javacOptions = Nil,
            dependencyModules = dependencyModules.asScala.toSeq,
          )
        }
        .toSeq
    } else {
      val knownNamespaces = getNamespaces.keySet.asScala.toSet
      val modulesById = getDependencyModules().asScala.map(m => m.id -> m).toMap
      getNamespaces.asScala.toSeq.map { (name, namespace) =>
        val dependsOnIds =
          namespace.getDependsOn.asScala.toSeq.distinct.flatMap { depName =>
            if (knownNamespaces.contains(depName)) {
              Some(
                new bsp4j.BuildTargetIdentifier(
                  MbtBuild.namespaceTargetId(depName)
                )
              )
            } else {
              scribe.warn(
                s"mbt-build: namespace '$name' dependsOn unknown namespace '$depName'."
              )
              None
            }
          }
        val globPatterns = namespace.getSources.asScala.toSeq.filter(isGlob)
        val nsModules = for {
          moduleId <- namespace.getDependencyModuleIds.asScala.toSeq
          module <- modulesById.get(moduleId).orElse {
            scribe.warn(
              s"mbt-build: namespace '$name' references unknown dependency module '$moduleId'."
            )
            None
          }
        } yield module
        MbtTarget(
          name = name,
          id =
            new bsp4j.BuildTargetIdentifier(MbtBuild.namespaceTargetId(name)),
          sources = namespace.getSources.asScala.toSeq
            .filterNot(isGlob),
          globMatchers = globPatterns.map(pattern =>
            MbtGlobMatcher(
              pattern = pattern,
              prefix = globPrefix(pattern),
              matcher = FileSystems.getDefault.getPathMatcher(
                "glob:" + globPatternForMatcher(pattern)
              ),
            )
          ),
          scalacOptions = namespace.getScalacOptions.asScala.toSeq,
          javacOptions = namespace.getJavacOptions.asScala.toSeq,
          dependencyModules = ArraySeq.from(nsModules),
          scalaVersion = Option(namespace.scalaVersion),
          javaHome = Option(namespace.javaHome),
          dependsOn = dependsOnIds,
          classDirectories = Option(namespace.classDirectories)
            .map(_.asScala.toSeq)
            .getOrElse(Nil),
          projectPath = Option(namespace.projectPath),
          configurations = namespace.getConfigurations,
          mainClasses = namespace.getMainClasses,
          uncheckedSources = namespace.getUncheckedSources.asScala.toSeq,
          testClasses = namespace.getTestClasses,
          kotlincOptions = namespace.getKotlincOptions.asScala.toSeq,
        )
      }
    }

  private def isGlob(pattern: String): Boolean = {
    val n = normalizeSlashes(pattern)
    n.exists(c => c == '*' || c == '?' || c == '[' || c == '{')
  }

  private def normalizeSlashes(s: String): String =
    s.trim.replace('\\', '/')

  /** Leading `./` is stripped so matchers align with workspace-relative paths. */
  private def globPatternForMatcher(pattern: String): String = {
    val n = normalizeSlashes(pattern)
    if (n.startsWith("./")) n.substring(2) else n
  }

  private def globPrefix(pattern: String): Option[Path] = {
    val literalSegments = globPatternForMatcher(pattern)
      .split('/')
      .toSeq
      .filter(_.nonEmpty)
      .takeWhile(segment => !isGlob(segment))
    literalSegments match {
      case head +: tail => Some(Paths.get(head, tail*))
      case _ => None
    }
  }
}

object MbtBuild {
  private val gson = new com.google.gson.Gson()
  private val gsonPretty =
    new com.google.gson.GsonBuilder()
      .setPrettyPrinting()
      .disableHtmlEscaping()
      .create()
  val LegacyTargetName = "default"

  def toJson(build: MbtBuild): String = gsonPretty.toJson(build)

  def empty: MbtBuild =
    MbtBuild(
      ju.Collections.emptyList(),
      new ju.LinkedHashMap[String, MbtNamespace](),
      ju.Collections.emptyList(),
    )

  def fromWorkspace(workspace: AbsolutePath): MbtBuild =
    fromFile(workspace.resolve(".metals/mbt.json").toNIO)

  def fromFile(file: Path): MbtBuild = load(file).build

  private[metals] case class Snapshot(build: MbtBuild, digest: Option[HashCode])

  private[metals] def load(
      file: Path,
      previous: Option[Snapshot] = None,
  ): Snapshot = try {
    if (!Files.isRegularFile(file)) {
      Snapshot(empty, None)
    } else {
      val text = Files.readString(file)
      val digest = Hashing.sha256().hashUnencodedChars(text)
      previous.filter(_.digest.contains(digest)).getOrElse {
        val build = gson.fromJson(text, classOf[MbtBuild])
        val (validModules, invalidModules) =
          build.getDependencyModules().asScala.partition(_.isValid)
        invalidModules.foreach { module =>
          scribe.warn(
            s"mbt-build: ignoring invalid dependency module ID '${module.id}'. Expected format: 'organization:name:version'."
          )
        }
        shareModuleIds(build)
        Snapshot(
          build.copy(dependencyModules = validModules.asJava),
          Some(digest),
        )
      }
    }
  } catch {
    case e: Exception =>
      scribe.warn(s"Failed to parse MBT build from JSON file '$file'", e)
      Snapshot(empty, None)
  }

  /**
   * Gson allocates a new string for every module reference in every namespace.
   * Replace them with the ID of the referenced module, so that memory use
   * depends on the number of unique modules.
   */
  private def shareModuleIds(build: MbtBuild): Unit = {
    val sharedIds =
      build.getDependencyModules().asScala.map(m => m.id -> m.id).toMap
    for {
      namespace <- build.getNamespaces.values.asScala
      ids <- Option(namespace.dependencyModules)
    } ids.replaceAll(id => sharedIds.getOrElse(id, id))
  }

  def namespaceTargetId(name: String): String = {
    s"mbt://namespace/$name"
  }

  /**
   * Merge two [[MbtBuild]] values produced by different importers.
   *
   * - `dependencyModules` are unioned and deduplicated by `id`.
   * - `namespaces` maps are merged; when the same key exists in both builds,
   *   the value from `other` wins and a warning is logged.
   */
  def merge(a: MbtBuild, b: MbtBuild): MbtBuild = {
    val mergedModules =
      (a.getDependencyModules().asScala ++ b.getDependencyModules().asScala)
        .distinctBy(_.id)
        .asJava

    val mergedNamespaces =
      new ju.LinkedHashMap[String, MbtNamespace](a.getNamespaces)
    b.getNamespaces.asScala.foreach { (key, ns) =>
      if (mergedNamespaces.containsKey(key))
        scribe.warn(
          s"mbt-merge: namespace '$key' is defined by multiple importers; last one wins."
        )
      mergedNamespaces.put(key, ns)
    }

    val mergedUncheckedSources =
      (Option(a.uncheckedSources)
        .getOrElse(ju.Collections.emptyList())
        .asScala ++
        Option(b.uncheckedSources)
          .getOrElse(ju.Collections.emptyList())
          .asScala).distinct.asJava

    MbtBuild(mergedModules, mergedNamespaces, mergedUncheckedSources)
  }

}
