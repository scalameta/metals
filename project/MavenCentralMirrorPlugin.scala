import sbt._
import sbt.Keys._

/**
 * On CI, resolve artifacts from Google's mirror of Maven Central first.
 *
 * Many CI jobs downloading from Maven Central at the same time get rate
 * limited (HTTP 429). Maven Central is still tried afterwards, for example
 * for artifacts that were published too recently to be mirrored.
 */
object MavenCentralMirrorPlugin extends AutoPlugin {
  override def trigger = allRequirements

  override def requires = sbt.plugins.JvmPlugin

  val mirror: MavenRepository =
    "google-maven-central" at
      "https://maven-central.storage-download.googleapis.com/maven2/"

  private def isCI: Boolean = sys.env.contains("CI")

  override def projectSettings = Seq(
    externalResolvers := {
      val resolvers = externalResolvers.value
      if (isCI) {
        // keep local repositories first, so that published locally artifacts
        // don't need a request to the mirror
        val (local, remote) = resolvers.filterNot(_ == mirror).span {
          case maven: MavenRepository => maven.root.startsWith("file:")
          case _ => true
        }
        local ++ (mirror +: remote)
      } else resolvers
    }
  )
}
