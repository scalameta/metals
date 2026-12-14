package scala.meta.internal.metals

import java.nio.file.Path

import scala.meta.internal.mtags

/**
 * Jars of a presentation compiler, loaded in their own classloader. That also
 * applies to [[MtagsBinaries.defaultScalaVersion]]: its compiler needs a Scala
 * 2.13 library, which is not the one that the server runs on.
 */
final case class MtagsBinaries(
    scalaVersion: String,
    jars: List[Path],
    isScala3PresentationCompiler: Boolean,
)

object MtagsBinaries {
  val defaultScalaVersion: String = mtags.BuildInfo.scalaCompilerVersion
}
