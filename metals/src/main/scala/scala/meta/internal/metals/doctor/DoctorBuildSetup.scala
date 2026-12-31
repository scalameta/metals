package scala.meta.internal.metals.doctor

import scala.meta.internal.builds.Digest

/**
 * What the Doctor knows about the build setup besides the build targets:
 * detected build tools, the last import and the build server connection.
 *
 * @param buildTools all build tools Metals detected in the workspace
 * @param lastImport the last recorded import of the build
 * @param buildServer name and version of the connected build server
 * @param bloop set when the connected build server is Bloop
 * @param bspState state of the connection to the build server
 * @param referenceIndex the index behind find references, set when the MBT
 *        reference provider is used
 */
final case class DoctorBuildSetup(
    buildTools: List[DoctorBuildToolInfo],
    lastImport: Option[DoctorLastImport],
    buildServer: Option[String],
    bloop: Option[DoctorBloopInfo],
    bspState: Option[DoctorBspState],
    referenceIndex: Option[DoctorReferenceIndex] = None,
)

object DoctorBuildSetup {
  val empty: DoctorBuildSetup =
    DoctorBuildSetup(Nil, None, None, None, None)
}

/**
 * @param cachedDocuments semanticdb documents of the MBT reference provider
 *        currently kept in memory
 * @param maxCachedDocuments the most documents kept in memory
 * @param persistentCache whether the disk cache of the documents is enabled
 */
final case class DoctorReferenceIndex(
    cachedDocuments: Int,
    maxCachedDocuments: Int,
    persistentCache: Boolean,
)

final case class DoctorBuildToolInfo(
    name: String,
    root: String,
    version: Option[String],
    minimumVersion: Option[String],
    recommendedVersion: Option[String],
)

/**
 * @param status status of the last recorded import
 * @param whenMillis when the status was recorded
 * @param buildFilesChanged whether the build files differ from the ones of
 *        the last import, `None` if that could not be determined
 */
final case class DoctorLastImport(
    status: Digest.Status,
    whenMillis: Long,
    buildFilesChanged: Option[Boolean],
)

final case class DoctorBloopInfo(
    version: String,
    minimumVersion: String,
    isSupported: Boolean,
)

/**
 * @param state state of the connection to the build server
 * @param lastError the last error reported by the build server
 */
final case class DoctorBspState(
    state: BspConnectionState,
    lastError: Option[String],
)

enum BspConnectionState(val description: String) {
  case Disconnected extends BspConnectionState("disconnected")
  case NotResponding extends BspConnectionState("not responding")
  case Connected extends BspConnectionState("connected")
  case ConnectedWithError
      extends BspConnectionState("connected, reported an error")
  case Unknown extends BspConnectionState("unknown")
}
