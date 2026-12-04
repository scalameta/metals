package scala.meta.internal.metals

import java.nio.file.Path

import scala.meta.internal.mtags

enum MtagsBinaries {
  case BuildIn
  case Artifacts(
      override val scalaVersion: String,
      jars: List[Path],
      isScala3PresentationCompiler: Boolean,
  )

  def scalaVersion: String =
    this match {
      case BuildIn => mtags.BuildInfo.scalaCompilerVersion
      case Artifacts(scalaVersion, _, _) => scalaVersion
    }
}

object MtagsBinaries {
  def isBuildIn(scalaVersion: String): Boolean =
    ScalaVersions.dropVendorSuffix(scalaVersion) == BuildIn.scalaVersion
}
