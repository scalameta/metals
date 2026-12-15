package scala.meta.internal.metals.notebook

import java.nio.file.Path

import scala.collection.concurrent.TrieMap
import scala.util.control.NonFatal

import scala.meta.internal.metals.Embedded
import scala.meta.internal.semver.SemVer

/**
 * The API an Almond kernel exposes to notebook cells without any import
 * (`kernel`, `publish`, `Html`, `Markdown`, `Input`, ...), see
 * https://almond.sh/docs/api-jupyter. The kernel isn't running while Metals
 * typechecks cells, so [[resolve]] downloads the jar that defines this API
 * and [[prelude]] declares the bindings the kernel would otherwise provide.
 *
 * Since Almond 0.16.0 that whole API (`almond.api.JupyterApi`,
 * `almond.display`, `almond.input`, `almond.interpreter.api` and
 * `jupyter.Displayers`) lives in the single `sh.almond::api` module, which
 * depends on nothing but the Scala library. It is fetched intransitively, so
 * the Scala library the build target uses stays the only one on the
 * classpath. Older Almond versions spread this API over other modules and
 * aren't supported.
 */
object AlmondApi {

  private[notebook] sealed trait AlmondJarResolution {
    def toOption: Option[Jars] = this match {
      case AlmondJarResolution.Ready(jars) => Some(jars)
      case AlmondJarResolution.Unsupported | AlmondJarResolution.Downloading |
          AlmondJarResolution.Failed =>
        None
    }
  }

  private[notebook] object AlmondJarResolution {
    case object Unsupported extends AlmondJarResolution
    case object Downloading extends AlmondJarResolution
    case object Failed extends AlmondJarResolution
    final case class Ready(jars: Jars) extends AlmondJarResolution
  }

  final case class Jars(classpath: List[Path], sources: List[Path])

  private val minimumVersion = "0.16.0"

  private val resolved = TrieMap.empty[(String, String), AlmondJarResolution]

  private def isSupported(almondVersion: String): Boolean =
    try SemVer.isCompatibleVersion(minimumVersion, almondVersion)
    catch { case NonFatal(_) => false }

  /**
   * Forgets failures, allowing retries.
   */
  private[notebook] def forgetFailures(): Unit =
    for ((key, AlmondJarResolution.Failed) <- resolved)
      resolved.remove(key, AlmondJarResolution.Failed)

  /**
   * Blocking, it may download the jar. Without a jar, cells are typechecked
   * without the Almond API.
   *
   * Resolve caches failures too.
   */
  private[notebook] def resolve(
      almondVersion: String,
      scalaBinaryVersion: String,
  ): AlmondJarResolution =
    if (!isSupported(almondVersion)) AlmondJarResolution.Unsupported
    else
      resolved.getOrElseUpdate(
        (almondVersion, scalaBinaryVersion),
        fetch(almondVersion, scalaBinaryVersion),
      )

  /**
   * What [[resolve]] would return, without blocking:
   * [[AlmondJarResolution.Downloading]] if the jar hasn't been fetched yet.
   */
  private[notebook] def resolvedNow(
      almondVersion: String,
      scalaBinaryVersion: String,
  ): AlmondJarResolution =
    if (!isSupported(almondVersion)) AlmondJarResolution.Unsupported
    else
      resolved.getOrElse(
        (almondVersion, scalaBinaryVersion),
        AlmondJarResolution.Downloading,
      )

  private def fetch(
      almondVersion: String,
      scalaBinaryVersion: String,
  ): AlmondJarResolution = {
    val dep = Embedded
      .dependencyOf("sh.almond", s"api_$scalaBinaryVersion", almondVersion)
      .withTransitive(false)
    def download(classifiers: Seq[String]) =
      try Embedded.downloadDependency(dep, classifiers = classifiers)
      catch { case NonFatal(_) => Nil }
    val classpath = download(Nil).filterNot(isSourcesJar)
    if (classpath.isEmpty) {
      scribe.warn(
        s"Could not fetch the Almond $almondVersion API for Scala $scalaBinaryVersion, notebook cells won't see it"
      )
      AlmondJarResolution.Failed
    } else
      // Only for hover docs and go to definition, cells typecheck without it.
      AlmondJarResolution.Ready(
        Jars(classpath, download(Seq("sources")).filter(isSourcesJar))
      )
  }

  private def isSourcesJar(path: Path): Boolean =
    path.getFileName.toString.endsWith("-sources.jar")

  /**
   * Mirrors the imports Almond's `AmmInterpreter` adds to every cell, plus
   * the `kernel` bridge it binds. `PrettyPrint` is left out, it's defined in
   * `scala-kernel-api`, which pulls in Ammonite and a Scala compiler.
   *
   * Placed above the object that wraps the cells, so a cell defining its own
   * `kernel`, `html` and so on shadows these instead of clashing with them,
   * like it would in the kernel.
   */
  private[notebook] val prelude: String =
    """|object MetalsAlmondPrelude { implicit val kernel: _root_.almond.api.JupyterApi = ??? }
       |import MetalsAlmondPrelude.kernel
       |import kernel.{publish, commHandler}
       |import kernel.publish.display
       |import _root_.almond.display.{Data, Display, FileLink, Html, IFrame, Image, Javascript, Json, Latex, Markdown, Math, ProgressBar, Svg, Text, TextDisplay, UpdatableDisplay}
       |import _root_.almond.display.Display.{html, js, latex, markdown, svg, text}
       |import _root_.almond.interpreter.api.DisplayData.DisplayDataSyntax
       |import _root_.almond.input.Input
       |""".stripMargin
}
