object SemanticDbSupport {

  private val Scala211Versions = getVersions(2, 11, 12 to 12)
  private val last212 = V.scala212.split('.').last.toInt
  private val Scala212Versions = getVersions(2, 12, 9 to last212)
  private val last213 = V.scala213.split('.').last.toInt
  private val Scala213Versions = getVersions(2, 13, 1 to last213)

  private val AllScalaVersions =
    Scala213Versions ++ Scala212Versions ++ Scala211Versions

  /**
   * The last semanticdb-scalac release for Scala versions which are no longer
   * published with V.scalameta. All other versions use V.scalameta.
   *
   * This used to be computed by querying Maven Central on every build load,
   * which got rate limited on CI (HTTP 429). To update it after changing
   * V.scalameta, check the latest version for each Scala version with:
   *
   *   cs complete-dep org.scalameta:semanticdb-scalac_<scala-version>:
   *
   * NOTE: When updating supported Scala versions, ensure V.scalameta is recent
   * enough to have semanticdb-scalac published for those versions. This is
   * especially important when sbt updates its meta-build Scala version.
   */
  private val lastPublished: Map[String, String] = Map(
    "2.11.12" -> "4.16.2",
    "2.12.9" -> "4.8.4",
    "2.12.10" -> "4.8.4",
    "2.12.11" -> "4.8.4",
    "2.12.12" -> "4.8.4",
    "2.12.13" -> "4.8.4",
    "2.12.14" -> "4.8.4",
    "2.12.15" -> "4.9.0",
    "2.12.16" -> "4.9.9",
    "2.12.17" -> "4.14.2",
    "2.13.1" -> "4.8.4",
    "2.13.2" -> "4.8.4",
    "2.13.3" -> "4.8.4",
    "2.13.4" -> "4.8.4",
    "2.13.5" -> "4.8.4",
    "2.13.6" -> "4.8.4",
    "2.13.7" -> "4.8.4",
    "2.13.8" -> "4.8.10",
    "2.13.9" -> "4.9.0",
    "2.13.10" -> "4.9.3",
    "2.13.11" -> "4.9.9",
    "2.13.12" -> "4.12.3",
    "2.13.13" -> "4.13.10",
    "2.13.14" -> "4.14.1",
  )

  val last: Map[String, String] =
    AllScalaVersions.map { scalaVersion =>
      scalaVersion -> lastPublished.getOrElse(scalaVersion, V.scalameta)
    }.toMap

  // returns versions from newest to oldest
  private def getVersions(major: Int, minor: Int, range: Range) = {
    val desc = if (range.step > 0) range.reverse else range
    desc.map { x => s"$major.$minor.$x" }
  }
}
