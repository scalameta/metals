package scala.meta.internal.metals.mbt.importer.bazel

import scala.meta.internal.metals.MetalsEnrichments.*
import scala.meta.internal.metals.mbt.MbtDependencyModule
import scala.meta.internal.metals.mbt.importer.BazelMavenJsonImporter
import scala.meta.internal.metals.mbt.importer.BazelMavenJsonImporter.ScannedExtDir

import com.google.gson.JsonElement
import com.google.gson.JsonObject

/**
 * New format (rules_jvm_external v5+):
 * <pre>
 * {
 *   "artifacts": {
 *     "com.google.guava:guava": {
 *       "version": "31.1-jre",
 *       "shasums": { "jar": "...", "sources": "..." }
 *     }
 *   }
 * }
 * </pre>
 */
class V5LockFileParser private[bazel] (artifacts: JsonObject)
    extends MavenLockFileParser {

  override def parse(
      repositoryNames: Seq[String],
      extDirs: Seq[BazelMavenJsonImporter.ScannedExtDir],
  ): Seq[MbtDependencyModule] = {
    val results = artifacts.entrySet().asScala.toSeq.flatMap { entry =>
      val coordKey = entry.getKey // e.g., "com.google.guava:guava"
      val artifactInfo = entry.getValue
      if (!artifactInfo.isJsonObject) None
      else
        parseArtifact(
          coordKey,
          artifactInfo,
          repositoryNames,
          extDirs,
        )
    }
    val (missingIds, modules) = results.partitionMap(identity)
    logMissingJars(missingIds)
    modules
  }

  private def parseArtifact(
      coordKey: String,
      artifactInfo: JsonElement,
      repositoryNames: Seq[String],
      extDirs: Seq[ScannedExtDir],
  ): Option[Either[String, MbtDependencyModule]] = {
    val info = artifactInfo.getAsJsonObject

    // Get version
    val version = Option(info.get("version"))
      .filter(_.isJsonPrimitive)
      .map(_.getAsString)

    val shasums = Option(info.get("shasums"))
      .filter(_.isJsonObject)
      .map(_.getAsJsonObject)

    // `"shasums": {"jar": null}` marks an artifact without a JAR (e.g. a POM-only
    // dependency), so there is nothing to look up. Entries without `shasums` are still looked up.
    val hasNoJar =
      shasums.exists(s => s.has("jar") && s.get("jar").isJsonNull)

    // Some artifacts have no plain JAR, only classifier JARs, e.g.
    // `"shasums": {"uber": "...", "sources": "..."}` or platform-specific
    // `{"linux-x86_64": "...", "linux-aarch_64": "..."}`. rules_jvm_external
    // fetches those into per-classifier repositories, and usually only some
    // of them (e.g. the one matching the host platform) are on disk.
    val jarClassifiers = shasums match {
      case Some(s) if !s.has("jar") =>
        s.keySet()
          .asScala
          .toSeq
          .filterNot(V5LockFileParser.nonJarClassifiers)
          .sorted
      case _ => Nil
    }

    version.flatMap { v =>
      if (v.contains("SNAPSHOT")) {
        scribe.debug(s"Skipping SNAPSHOT: $coordKey:$v")
        None
      } else if (hasNoJar) {
        scribe.debug(s"Skipping artifact without a JAR: $coordKey:$v")
        None
      } else {
        val parts = coordKey.split(":")
        if (parts.length != 2) None
        else {
          val (groupId, artifactId) = (parts(0), parts(1))
          val id = s"$groupId:$artifactId:$v"

          // Find JAR file path
          val jarPath =
            if (jarClassifiers.isEmpty)
              findJarPath(groupId, artifactId, v, repositoryNames, extDirs)
            else
              jarClassifiers.view.flatMap { classifier =>
                findClassifierJarPath(
                  groupId,
                  artifactId,
                  v,
                  classifier,
                  repositoryNames,
                  extDirs,
                )
              }.headOption

          val module = jarPath.map { jar =>
            val sourcesPath =
              findSourcesPath(
                groupId,
                artifactId,
                v,
                repositoryNames,
                extDirs,
              )

            MbtDependencyModule(
              id = id,
              jar = jar,
              sources = sourcesPath.orNull,
            )
          }
          Some(module.toRight(id))
        }
      }
    }
  }

}

object V5LockFileParser {

  /** `shasums` keys that don't hold the artifact's classes. */
  private val nonJarClassifiers: Set[String] =
    Set("sources", "jar_sources", "javadoc")
}
