package scala.meta.internal.metals.mbt.importer.bazel

import java.nio.file.Files
import java.nio.file.Path

import scala.meta.internal.metals.MetalsEnrichments.*
import scala.meta.internal.metals.mbt.MbtDependencyModule
import scala.meta.internal.metals.mbt.importer.BazelMavenJsonImporter.ScannedExtDir
import scala.meta.io.AbsolutePath

import com.google.gson.JsonObject

object MavenLockFileParser {
  def create(json: JsonObject): Option[MavenLockFileParser] = {
    Option(json.getAsJsonObject("artifacts")) match {
      case Some(artifacts) =>
        scribe.debug("Using the v5 parser for the rules_jvm_external lock file")
        Some(new V5LockFileParser(artifacts))
      case None =>
        Option(json.getAsJsonObject("dependency_tree"))
          .flatMap(dt => Option(dt.getAsJsonArray("dependencies"))) match {
          case Some(dependencies) =>
            scribe.debug(
              "Using the legacy (v4 and earlier) parser for the rules_jvm_external lock file"
            )
            Some(new LegacyLockFileParser(dependencies))
          case None =>
            // Unknown format; possibly a newer version, or not a lock file at all
            scribe.warn(
              "Could not determine the format of rules_jvm_external lock file; skipping"
            )
            None
        }
    }
  }

  /**
   * Mirrors rules_jvm_external's `escape`, used to build per-artifact
   * repository names.
   */
  private def escape(s: String): String =
    s.replace('.', '_')
      .replace('-', '_')
      .replace(':', '_')
      .replace('/', '_')
      .replace('+', '_')
      .replace('$', '_')
      .replace("[", "")
      .replace("]", "")
      .takeWhile(_ != ',')

  /**
   * Convert artifact coordinates to Bzlmod directory name format.
   * Example: com.google.guava:guava:32.1.3-android -> com_google_guava_guava_32_1_3_android
   */
  private def toBzlmodArtifactDir(
      groupId: String,
      artifactId: String,
      version: String,
  ): String =
    s"${escape(groupId)}_${escape(artifactId)}_${escape(version)}"

  /**
   * Convert artifact coordinates to Bzlmod sources directory name formats.
   * Example: com.google.guava:guava:32.1.3-android -> com_google_guava_guava_sources_32_1_3_android
   */
  private def toBzlmodSourcesDirs(
      groupId: String,
      artifactId: String,
      version: String,
  ): Seq[String] =
    Seq("sources", "jar_sources").map(classifier =>
      toBzlmodClassifierDir(groupId, artifactId, classifier, version)
    )

  /**
   * Convert artifact coordinates with a classifier to Bzlmod directory name format.
   * Example: com.cedarpolicy:cedar-java:uber:4.9.0 -> com_cedarpolicy_cedar_java_uber_4_9_0
   */
  private def toBzlmodClassifierDir(
      groupId: String,
      artifactId: String,
      classifier: String,
      version: String,
  ): String =
    s"${escape(groupId)}_${escape(artifactId)}_${escape(classifier)}_${escape(version)}"
}

trait MavenLockFileParser {
  import MavenLockFileParser.*

  def parse(
      repositoryNames: Seq[String],
      extDirs: Seq[ScannedExtDir],
  ): Seq[MbtDependencyModule]

  protected def logMissingJars(missingIds: Seq[String]): Unit =
    if (missingIds.nonEmpty) {
      val preview = missingIds.take(5).mkString(", ")
      val more =
        if (missingIds.sizeIs > 5) s" (and ${missingIds.size - 5} more)"
        else ""
      scribe.debug(
        s"bazel-mbt: ${missingIds.size} Maven artifact JAR(s) not found locally: $preview$more"
      )
    }

  /**
   * Find JARs inside Bzlmod maven repository roots such as:
   * rules_jvm_external++maven+unpinned_maven/v1/https/... or, for an
   * extension wrapping rules_jvm_external, +maven_wrapper+unpinned_maven/v1/https/...
   */
  protected def findInExternalRepositories(
      scanned: ScannedExtDir,
      relativePaths: Seq[String],
      repositoryNames: Seq[String],
  ): Option[AbsolutePath] = {
    val directMatch =
      relativePaths.map(path => scanned.dir.resolve(path)).find(_.exists)

    directMatch.orElse {
      val bzlmodRepositoryNames =
        repositoryNames.flatMap(repo => Seq(repo, s"unpinned_$repo")).distinct

      val candidateRepositories = bzlmodRepositoryNames
        .flatMap(repo => scanned.bzlmodEntriesBySuffix.getOrElse(repo, Nil))
        .filter(_.isDirectory)

      val repositoryRelativePaths = relativePaths.flatMap { path =>
        path +: bzlmodRepositoryNames.map(repo => path.stripPrefix(s"$repo/"))
      }.distinct

      val found = candidateRepositories.view.flatMap { repo =>
        repositoryRelativePaths
          .map(path => repo.resolve(path))
          .find(_.exists)
      }.headOption

      if (candidateRepositories.nonEmpty && found.isEmpty) {
        scribe.debug(
          s"JAR not found in central maven repos " +
            s"${candidateRepositories.map(_.filename).mkString(", ")}; " +
            s"tried: [${repositoryRelativePaths.mkString(", ")}]"
        )
      }

      found.map { maybeSymlink =>
        // The "unpinned" repository is a symlink to the actual location of the artifacts.
        // If the workspace uses the lock file, this symlink may be removed automatically
        // once the dependencies have been pinned.
        // To ensure the JAR is still found, we need to dealias the symlink.
        val actualPath = maybeSymlink.dealias
        scribe.debug(s"Dealiased $maybeSymlink to $actualPath")
        actualPath
      }
    }
  }

  /**
   * Find the JAR file in the Bazel external directory.
   *
   * Bazel stores external dependencies in different patterns:
   *
   * Bzlmod mode (Bazel 6+):
   *   {output_base}/external/{ext_prefix}{artifact_dir}_{version}/file/v1/{group_path}/{artifact}/{version}/{artifact}-{version}.jar
   *   Examples:
   *   - rules_jvm_external~6.2~maven~com_google_guava_guava_32_1_3_android/file/v1/...
   *   - rules_jvm_external++maven+com_google_guava_guava_33_4_8_jre/file/v1/...
   *   - +maven_wrapper+com_google_guava_guava_33_4_8_jre/file/v1/...
   *
   * WORKSPACE mode:
   *   {output_base}/external/maven/v1/https/repo1.maven.org/maven2/{group_path}/{artifact}/{version}/{artifact}-{version}.jar
   */
  protected def findJarPath(
      groupId: String,
      artifactId: String,
      version: String,
      repositoryNames: Seq[String],
      extDirs: Seq[ScannedExtDir],
  ): Option[String] =
    findArtifactPath(
      groupId,
      artifactId,
      version,
      fileName = s"$artifactId-$version.jar",
      bzlmodDirs = Seq(toBzlmodArtifactDir(groupId, artifactId, version)),
      repositoryNames,
      extDirs,
    )

  /**
   * Find a JAR with a classifier, such as `uber`, `shaded` or `linux-x86_64`,
   * fetched by rules_jvm_external as e.g.
   * `{ext_prefix}com_cedarpolicy_cedar_java_uber_4_9_0/file/v1/.../cedar-java-4.9.0-uber.jar`.
   */
  protected def findClassifierJarPath(
      groupId: String,
      artifactId: String,
      version: String,
      classifier: String,
      repositoryNames: Seq[String],
      extDirs: Seq[ScannedExtDir],
  ): Option[String] =
    findArtifactPath(
      groupId,
      artifactId,
      version,
      fileName = s"$artifactId-$version-$classifier.jar",
      bzlmodDirs =
        Seq(toBzlmodClassifierDir(groupId, artifactId, classifier, version)),
      repositoryNames,
      extDirs,
    )

  /**
   * Find the sources JAR file.
   */
  protected def findSourcesPath(
      groupId: String,
      artifactId: String,
      version: String,
      repositoryNames: Seq[String],
      extDirs: Seq[ScannedExtDir],
  ): Option[String] =
    findArtifactPath(
      groupId,
      artifactId,
      version,
      fileName = s"$artifactId-$version-sources.jar",
      bzlmodDirs = toBzlmodSourcesDirs(groupId, artifactId, version),
      repositoryNames,
      extDirs,
    )

  private def findArtifactPath(
      groupId: String,
      artifactId: String,
      version: String,
      fileName: String,
      bzlmodDirs: Seq[String],
      repositoryNames: Seq[String],
      extDirs: Seq[ScannedExtDir],
  ): Option[String] = {
    val groupPath = groupId.replace('.', '/')
    val workspacePatterns =
      workspaceArtifactPatterns(
        repositoryNames,
        groupPath,
        artifactId,
        version,
        fileName,
      )

    extDirs.view
      .flatMap { scanned =>
        findBzlmodJar(
          scanned,
          bzlmodDirs,
          groupPath,
          artifactId,
          version,
          fileName,
        ).orElse(
          findInExternalRepositories(
            scanned,
            workspacePatterns,
            repositoryNames,
          )
        )
      }
      .headOption
      .orElse {
        // Fall back to local Maven cache
        val m2Path = Path.of(
          System.getProperty("user.home"),
          ".m2",
          "repository",
          groupPath,
          artifactId,
          version,
          fileName,
        )
        if (Files.exists(m2Path)) Some(AbsolutePath(m2Path)) else None
      }
      .map(_.toURI.toString)
  }

  private def workspaceArtifactPatterns(
      repositoryNames: Seq[String],
      groupPath: String,
      artifactId: String,
      version: String,
      fileName: String,
  ): Seq[String] =
    (repositoryNames.map(repo =>
      s"$repo/v1/https/repo1.maven.org/maven2/$groupPath/$artifactId/$version/$fileName"
    ) ++ Seq(
      s"maven/v1/https/repo1.maven.org/maven2/$groupPath/$artifactId/$version/$fileName",
      s"maven/$groupPath/$artifactId/$version/$fileName",
    )).distinct

  /**
   * Find JAR in Bzlmod external directory by matching the trailing repository
   * segment (`+<artifactDir>` in Bazel 8+, `~<artifactDir>` in Bazel 6/7),
   * regardless of whether `rules_jvm_external` was used directly or wrapped by
   * a custom module extension. All copies of a given coordinate are identical
   * (pinned by checksum), so any extension's copy is acceptable.
   */
  private def findBzlmodJar(
      scanned: ScannedExtDir,
      artifactDirs: Seq[String],
      groupPath: String,
      artifactId: String,
      version: String,
      jarName: String,
  ): Option[AbsolutePath] = {
    val candidates = for {
      artifactDir <- artifactDirs
      dir <- scanned.bzlmodEntriesBySuffix.getOrElse(artifactDir, Nil)
      jarPath <- Seq(
        dir.resolve(s"file/v1/$groupPath/$artifactId/$version/$jarName"),
        // some artifacts are directly in the directory
        dir.resolve(s"file/$jarName"),
      )
    } yield jarPath
    val found = candidates.find(_.exists)
    found.foreach(jar => scribe.debug(s"Found Bzlmod JAR: $jar"))
    found
  }

}
