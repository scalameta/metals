package scala.meta.internal.metals.notebook

import java.nio.file.Path

import scala.collection.concurrent.TrieMap
import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.concurrent.Promise
import scala.util.Failure
import scala.util.Success
import scala.util.Try
import scala.util.control.NonFatal

import scala.meta.internal.metals.Embedded
import scala.meta.internal.semver.SemVer

/**
 * The API an Almond kernel exposes to notebook cells without any import
 * (`kernel`, `publish`, `Html`, `Markdown`, `Input`, ...), see
 * https://almond.sh/docs/api-jupyter. The kernel isn't running while Metals
 * typechecks cells, so [[fetch]] downloads the jar that defines this API
 * and [[prelude]] declares the bindings the kernel would otherwise provide.
 *
 * Since Almond 0.16.0 that whole API (`almond.api.JupyterApi`,
 * `almond.display`, `almond.input`, `almond.interpreter.api` and
 * `jupyter.Displayers`) lives in the single `sh.almond::api` module, which
 * depends on nothing but the Scala library. It is fetched intransitively, so
 * the Scala library the build target uses stays the only one on the
 * classpath. Older Almond versions spread this API over other modules and
 * aren't supported.
 *
 * This object is the only owner of that download's state: one download per
 * [[Key]], shared by every notebook asking for it. Callers keep a [[Key]],
 * never the jars, and look the jars up again on every read, so a download
 * that finishes late can only fill in its own [[Key]] and can't apply to a
 * notebook that has since moved to another Scala or Almond version.
 *
 * What a download is doing is deliberately visible: [[resolution]] and
 * [[fetch]] report it as an [[AlmondJarResolution]], down to the resolver's
 * own error in [[AlmondJarResolution.Failed]], so that callers can show or
 * log it. That status only flows out. Nothing here accepts an
 * [[AlmondJarResolution]] or [[Jars]] back, and it is derived from the
 * downloads on every call rather than stored, so a caller can't set it or
 * make it stale. The only ways to change it are [[fetch]], which starts a
 * download, and [[forgetFailures]], which allows a retry.
 */
object AlmondApi {

  /**
   * Where the jars for one [[Key]] stand. Derived from [[AlmondApi]]'s
   * downloads on every call, never stored.
   */
  private[notebook] sealed trait AlmondJarResolution {
    def toOption: Option[Jars] = this match {
      case AlmondJarResolution.Ready(jars) => Some(jars)
      case AlmondJarResolution.Unsupported | AlmondJarResolution.NotRequested |
          AlmondJarResolution.Downloading | AlmondJarResolution.Failed(_) =>
        None
    }
  }

  private[notebook] object AlmondJarResolution {

    /** The Almond version is older than the single `api` module. */
    case object Unsupported extends AlmondJarResolution

    /** Never fetched, or its failure was forgotten, see [[forgetFailures]]. */
    case object NotRequested extends AlmondJarResolution
    case object Downloading extends AlmondJarResolution

    /** `reason` is why the download failed, as the resolver reported it. */
    final case class Failed(reason: String) extends AlmondJarResolution
    final case class Ready(jars: Jars) extends AlmondJarResolution
  }

  final case class Jars(classpath: List[Path], sources: List[Path])

  /** Identifies one download of the API jars. */
  private[notebook] final case class Key(
      almondVersion: String,
      scalaBinaryVersion: String,
  )

  private val minimumVersion = "0.16.0"

  /**
   * One download per key, shared by every notebook asking for it. It fails
   * with the resolver's own error if the jars couldn't be fetched.
   */
  private val downloads = TrieMap.empty[Key, Future[Jars]]

  private def isSupported(almondVersion: String): Boolean =
    try SemVer.isCompatibleVersion(minimumVersion, almondVersion)
    catch { case NonFatal(_) => false }

  private def finished(download: Try[Jars]): AlmondJarResolution =
    download match {
      case Success(jars) => AlmondJarResolution.Ready(jars)
      case Failure(e) =>
        AlmondJarResolution.Failed(Option(e.getMessage).getOrElse(e.toString))
    }

  /**
   * Forgets failed downloads, so that the next [[fetch]] retries them.
   */
  private[notebook] def forgetFailures(): Unit =
    for {
      (key, download) <- downloads
      if download.value.exists(_.isFailure)
    } downloads.remove(key, download)

  /**
   * Where the jars for `key` stand, without blocking. Only
   * [[AlmondJarResolution.Ready]] has jars; otherwise cells are typechecked
   * without the Almond API.
   */
  private[notebook] def resolution(key: Key): AlmondJarResolution =
    if (!isSupported(key.almondVersion)) AlmondJarResolution.Unsupported
    else
      downloads.get(key) match {
        case None => AlmondJarResolution.NotRequested
        case Some(download) =>
          download.value.fold[AlmondJarResolution](
            AlmondJarResolution.Downloading
          )(finished)
      }

  /**
   * Starts downloading the jars for `key`, unless that has already started.
   * Completes with what [[resolution]] then says for `key`, at once if the
   * download had already finished. Failures are cached too, until
   * [[forgetFailures]].
   */
  private[notebook] def fetch(
      key: Key
  )(implicit ec: ExecutionContext): Future[AlmondJarResolution] =
    if (!isSupported(key.almondVersion))
      Future.successful(AlmondJarResolution.Unsupported)
    else {
      val promise = Promise[Jars]()
      // `putIfAbsent` rather than `getOrElseUpdate`, which may evaluate its
      // argument, and so start a download, even if another caller wins.
      val download = downloads.putIfAbsent(key, promise.future) match {
        case Some(started) => started
        case None =>
          promise.completeWith(Future(downloadJars(key)))
          promise.future
      }
      // A finished download stays completed, see `NotebookProvider`.
      download.value match {
        case Some(done) => Future.successful(finished(done))
        case None => download.transform(done => Success(finished(done)))
      }
    }

  /** Blocking. Throws, with the resolver's own error, if it can't. */
  private def downloadJars(key: Key): Jars = {
    val Key(almondVersion, scalaBinaryVersion) = key
    val dep = Embedded
      .dependencyOf("sh.almond", s"api_$scalaBinaryVersion", almondVersion)
      .withTransitive(false)
    def download(classifiers: Seq[String]) =
      Embedded.downloadDependency(dep, classifiers = classifiers)
    try {
      val classpath = download(Nil).filterNot(isSourcesJar)
      if (classpath.isEmpty)
        throw new NoSuchElementException(s"$dep resolved to no jars")
      // Only for hover docs and go to definition, cells typecheck without
      // them, so failing to fetch them doesn't fail the download.
      val sources =
        try download(Seq("sources")).filter(isSourcesJar)
        catch {
          case NonFatal(e) =>
            scribe.warn(
              s"Could not fetch the Almond $almondVersion API sources for Scala $scalaBinaryVersion",
              e,
            )
            Nil
        }
      Jars(classpath, sources)
    } catch {
      case NonFatal(e) =>
        scribe.warn(
          s"Could not fetch the Almond $almondVersion API for Scala $scalaBinaryVersion, notebook cells won't see it",
          e,
        )
        throw e
    }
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
