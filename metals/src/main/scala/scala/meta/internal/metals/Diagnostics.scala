package scala.meta.internal.metals

import java.util as ju
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicReference

import scala.collection.concurrent.TrieMap
import scala.collection.mutable
import scala.util.Try

import scala.meta.inputs.Input
import scala.meta.internal.metals.JsonParser.*
import scala.meta.internal.metals.MetalsEnrichments.*
import scala.meta.internal.metals.PositionSyntax.*
import scala.meta.internal.metals.ScalacDiagnostic.DiagnosticData
import scala.meta.internal.metals.config.UserConfiguration
import scala.meta.internal.parsing.TokenEditDistance
import scala.meta.io.AbsolutePath

import ch.epfl.scala.bsp4j
import ch.epfl.scala.bsp4j.BuildTargetIdentifier
import org.eclipse.lsp4j as l
import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.PublishDiagnosticsParams
import org.eclipse.lsp4j.services.LanguageClient

private final case class CompilationStatus(
    code: bsp4j.StatusCode,
    errors: Int,
)

case class DiagnosticWithOrigin(diagnostic: Diagnostic, originId: String)

/**
 * Converts diagnostics from the build server and Scalameta parser into LSP diagnostics.
 *
 * BSP diagnostics have different semantics from LSP diagnostics with regards to how they
 * are published. BSP diagnostics can be accumulated when `reset=false`, meaning the client
 * (Metals) is responsible for aggregating multiple `build/publishDiagnostics` notifications
 * into a single `textDocument/publishDiagnostics` notification.
 *
 * Another challenge is to consolidate syntax errors on every keystroke with type errors
 * on batch compile because positions get stale in batch compile errors as you type new
 * syntax errors. To solve this problem we use token edit distance the same way we support
 * goto definition in stale buffers.
 */
final class Diagnostics(
    buffers: Buffers,
    languageClient: LanguageClient,
    statistics: StatisticsConfig,
    workspace: Option[AbsolutePath],
    scalaVersionSelector: ScalaVersionSelector,
    buildTargets: BuildTargets,
    downstreamTargets: PreviouslyCompiledDownsteamTargets,
    config: MetalsServerConfig,
    userConfig: () => UserConfiguration,
    clientConfig: ClientConfiguration,
) {
  private val diagnostics =
    TrieMap.empty[AbsolutePath, ju.Queue[DiagnosticWithOrigin]]
  private val syntaxError =
    TrieMap.empty[AbsolutePath, Diagnostic]
  private val scalafixDiagnostics =
    TrieMap.empty[AbsolutePath, List[Diagnostic]]
  private val pcDiagnostics =
    TrieMap.empty[AbsolutePath, List[Diagnostic]]
  private val snapshots =
    TrieMap.empty[AbsolutePath, Input.VirtualFile]
  private val lastPublished =
    new AtomicReference[AbsolutePath]()
  private val diagnosticsBuffer =
    new ConcurrentLinkedQueue[AbsolutePath]()
  private val compileTimer =
    TrieMap.empty[BuildTargetIdentifier, Timer]
  private val compilationStatus =
    TrieMap.empty[BuildTargetIdentifier, CompilationStatus]

  def forFile(path: AbsolutePath): Seq[Diagnostic] = {
    diagnostics
      .getOrElse(path, new ConcurrentLinkedQueue[DiagnosticWithOrigin]())
      .asScala
      .map(_.diagnostic)
      .toList
  }

  def allDiagnostics: Seq[(AbsolutePath, Diagnostic)] =
    diagnostics.toList.flatMap { (path, queue) =>
      queue.asScala.map(diag => (path, diag.diagnostic))
    }

  def reset(): Unit = {
    val keys =
      diagnostics.keys ++ scalafixDiagnostics.keys ++ pcDiagnostics.keys
    diagnostics.clear()
    scalafixDiagnostics.clear()
    pcDiagnostics.clear()
    keys.foreach { key => publishDiagnostics(key) }
  }

  def reset(paths: Seq[AbsolutePath]): Unit =
    for (path <- paths if diagnostics.contains(path)) {
      val _ = diagnostics.remove(path)
      publishDiagnostics(path)
    }

  def onStartCompileBuildTarget(target: BuildTargetIdentifier): Unit = {
    if (statistics.isDiagnostics) {
      compileTimer(target) = new Timer(Time.system)
    }
  }

  def onFinishCompileBuildTarget(
      report: bsp4j.CompileReport,
      statusCode: bsp4j.StatusCode,
      originId: String,
  ): Unit = {
    val target = report.getTarget()

    // if we use best effort compilation downstream targets
    // should get recompiled even if compilation fails
    def shouldUnpublishForDownstreamTargets =
      !(buildTargets
        .scalaTarget(target)
        .exists(_.isBestEffort) && config.enableBestEffort)
    if (statusCode.isError && shouldUnpublishForDownstreamTargets) {
      removeInverseDependenciesDiagnostics(target)
    } else {
      downstreamTargets.remove(target)
    }

    // Bazel doesn't clean diagnostics for paths with no errors, so instead we remove everything
    // from previous compilations.
    val isBazel = buildTargets.buildServerOf(target).exists(_.isBazel)
    if (isBazel) {
      diagnostics
        .filter { (path, _) =>
          buildTargets.inverseSources(path).exists(target => target == target)
        }
        .foreach { (path, queue) =>
          val updatedQueue = queue.asScala.filter {
            case DiagnosticWithOrigin(_, diagOriginId) =>
              diagOriginId == originId
          }
          if (updatedQueue.isEmpty) {
            reset(Seq(path))
          }
          diagnostics.remove(path)

        }
    }
    publishDiagnosticsBuffer()

    val _ = compileTimer.remove(target)
    val status = CompilationStatus(statusCode, report.getErrors())
    compilationStatus.update(target, status)
  }

  def onSyntaxError(path: AbsolutePath, diags: List[Diagnostic]): Unit = {
    if (!userConfig().presentationCompilerDiagnostics) {
      diags.headOption match {
        case Some(diagnostic)
            if !workspace.exists(path.isInReadonlyDirectory) =>
          syntaxError(path) = diagnostic
          publishDiagnostics(path)
        case _ =>
          onClose(path)
      }
    }
  }

  def onClose(path: AbsolutePath): Unit = {
    val hadDiags =
      if (path.isWorksheet) {
        val hadWorksheetDiags =
          diagnostics.remove(path).exists(!_.isEmpty)
        syntaxError.remove(path).isDefined || hadWorksheetDiags
      } else syntaxError.remove(path).isDefined

    val hadScalafixDiags = scalafixDiagnostics.remove(path).isDefined
    val hadPcDiags = pcDiagnostics.remove(path).isDefined
    if (hadDiags || hadScalafixDiags || hadPcDiags) {
      publishDiagnostics(path)
    }
  }

  def didDelete(path: AbsolutePath): Unit = {
    val _ = diagnostics.remove(path)
    val _ = syntaxError.remove(path)
    val _ = scalafixDiagnostics.remove(path)
    val _ = pcDiagnostics.remove(path)

    languageClient.publishDiagnostics(
      new PublishDiagnosticsParams(
        path.toURI.toString(),
        ju.Collections.emptyList(),
      )
    )
  }

  def didChange(path: AbsolutePath): Unit = {
    if (userConfig().presentationCompilerDiagnostics) {
      return
    }
    publishDiagnostics(path)
  }

  def onBuildPublishDiagnostics(
      params: bsp4j.PublishDiagnosticsParams
  ): Unit = {
    val diagnostics =
      for {
        path <- Try(params.getTextDocument.getUri.toAbsolutePath).toOption
        shouldShowExplainDiagnostic = buildTargets
          .inverseSources(path)
          .flatMap(buildTargets.scalaTarget)
          .exists(target => target.supportExplainDiagnostic)
        isVirtualDocumentSupported = clientConfig
          .isVirtualDocumentSupported() && shouldShowExplainDiagnostic
        diagnostics = params
          .getDiagnostics()
          .asScala
          .map(
            _.toLsp(
              path,
              isVirtualDocumentSupported,
            )
          )
          .toSeq
        if (path.isFile)
        _ = onPublishDiagnostics(
          path,
          diagnostics,
          params.getReset(),
          params.getOriginId(),
        )
      } yield diagnostics

    val _ = diagnostics.getOrElse {
      scribe.warn(
        s"Invalid text document uri received from build server: ${params.getTextDocument.getUri}"
      )
    }
  }

  def onPublishDiagnostics(
      path: AbsolutePath,
      diagnostics: Seq[Diagnostic],
      isReset: Boolean,
      originId: String,
  ): Unit = {
    val isSamePathAsLastDiagnostic = path == lastPublished.get()
    lastPublished.set(path)
    val queue = this.diagnostics.getOrElseUpdate(
      path,
      new ConcurrentLinkedQueue[DiagnosticWithOrigin](),
    )
    if (isReset) {
      queue.clear()
      val _ = snapshots.remove(path)
    }
    if (queue.isEmpty && !diagnostics.isEmpty) {
      snapshots(path) = path.toInput
    }
    diagnostics.foreach { diagnostic =>
      queue.add(DiagnosticWithOrigin(diagnostic, originId))
    }

    // NOTE(olafur): we buffer up several diagnostics for the same path before forwarding
    // them to the editor client. Without buffering, we risk publishing an exponential number
    // notifications for a file with N number of diagnostics:
    // Notification 1: [1]
    // Notification 2: [1, 2]
    // Notification 3: [1, 2, 3]
    // Notification N: [1, ..., N]
    if (isReset || !isSamePathAsLastDiagnostic) {
      publishDiagnosticsBuffer()
      publishDiagnostics(path, queue)
    } else {
      val _ = diagnosticsBuffer.add(path)
    }
  }

  private def removeInverseDependenciesDiagnostics(
      buildTarget: BuildTargetIdentifier
  ) = {
    val inverseDeps =
      buildTargets.allInverseDependencies(buildTarget).diff(Set(buildTarget))

    val targets = for {
      path <- diagnostics.keySet
      targets <- buildTargets.sourceBuildTargets(path)
      targetSet = targets.toSet
      /* We add the check for `!targetSet.contains(buildTarget)` to avoid removing diagnostics
       * if a file is duplicated across targets */
      if targets.exists(inverseDeps.apply) && !targetSet.contains(buildTarget)
    } yield {
      val _ = diagnostics.remove(path)
      publishDiagnostics(path)
      targets
    }

    val targetsSet = targets.flatten.toSet
    if (targetsSet.nonEmpty) {
      val _ = downstreamTargets.addMapping(buildTarget, targetsSet)
    }
  }

  /** Build server diagnostics together with presentation compiler ones (e.g. Java). */
  def getFileAndPcDiagnostics(path: AbsolutePath): List[Diagnostic] =
    (getFileDiagnostics(path).flatMap(toFreshDiagnostic(path, _)) ++
      pcDiagnostics.getOrElse(path, Nil))
      .distinctBy(d => (d.getRange, d.getMessageAsString))

  private def publishDiagnostics(path: AbsolutePath): Unit = {
    publishDiagnostics(
      path,
      diagnostics.getOrElse(path, new ju.LinkedList[DiagnosticWithOrigin]()),
    )
  }

  def hasCompilationErrors(buildTarget: BuildTargetIdentifier): Boolean = {
    compilationStatus
      .get(buildTarget)
      .map(status => status.code.isError || status.errors > 0)
      .getOrElse(false)
  }

  def upstreamTargetsWithCompilationErrors(
      buildTarget: BuildTargetIdentifier
  ): List[BuildTargetIdentifier] = {
    buildTargets
      .buildTargetTransitiveDependencies(buildTarget)
      .filter(id => id != buildTarget && hasCompilationErrors(id))
      .toList
  }

  def onScalafixLint(path: AbsolutePath, diags: List[Diagnostic]): Unit = {
    if (diags.nonEmpty)
      scalafixDiagnostics(path) = diags
    else
      scalafixDiagnostics.remove(path): Unit
    publishDiagnostics(path)
  }

  def hasSyntaxError(path: AbsolutePath): Boolean =
    syntaxError.contains(path)

  def hasDiagnosticError(path: AbsolutePath): Boolean = {
    def isError(d: Diagnostic): Boolean =
      d.getSeverity() == l.DiagnosticSeverity.Error
    val hasBspError = diagnostics
      .get(path)
      .exists(_.asScala.exists(d => isError(d.diagnostic)))
    val hasPcError = pcDiagnostics.get(path).exists(_.exists(isError))
    hasBspError || hasPcError
  }

  def getFileDiagnostics(path: AbsolutePath): List[Diagnostic] =
    diagnostics.get(path).map(_.asScala.map(_.diagnostic).toList).getOrElse(Nil)

  private def publishDiagnostics(
      path: AbsolutePath,
      queue: ju.Queue[DiagnosticWithOrigin],
  ): Unit = {
    if (!path.isFile) return didDelete(path)
    val uri = path.toURI.toString
    val pcDiags = pcDiagnostics.getOrElse(path, Nil)
    val all = new ju.ArrayList[Diagnostic](queue.size() + pcDiags.size + 1)
    for (d <- pcDiags) {
      all.add(d)
    }
    for {
      diagnostic <- queue.asScala
      freshDiagnostic <- toFreshDiagnostic(path, diagnostic.diagnostic)
      if !overlapsPcDiagnostic(freshDiagnostic, pcDiags)
    } {
      all.add(freshDiagnostic)
    }
    for {
      d <- syntaxError.get(path)
      // De-duplicate only the most common and basic syntax errors.
      isSameMessage = all.asScala.exists(diag =>
        diag.getRange() == d
          .getRange() && diag.getMessageAsString == d.getMessageAsString
      )
      isDuplicate =
        d.getMessageAsString
          .replace("`", "")
          .startsWith("identifier expected but") &&
          all.asScala.exists { other =>
            other.getMessageAsString
              .replace("`", "")
              .startsWith("identifier expected") &&
            other.getRange().getStart() == d.getRange().getStart()
          }
      if !isDuplicate && !isSameMessage
    } {
      all.add(d)
    }
    for (scalafixDiag <- scalafixDiagnostics.getOrElse(path, Nil))
      all.add(scalafixDiag)
    languageClient.publishDiagnostics(new PublishDiagnosticsParams(uri, all))
  }

  def publishDiagnosticsNotAdjusted(
      path: AbsolutePath,
      ds: List[Diagnostic],
  ): Unit = {
    if (userConfig().presentationCompilerDiagnostics) {
      // A compile started while the file was open can finish after didClose.
      // Drop that result so a closed file, including a sourcepath dependency,
      // does not get its errors published again.
      if (!buffers.contains(path)) {
        if (pcDiagnostics.remove(path).isDefined) publishDiagnostics(path)
      } else {
        if (ds.isEmpty) pcDiagnostics.remove(path): Unit
        else pcDiagnostics(path) = ds
        publishDiagnostics(path)
      }
    }
  }

  private def overlapsPcDiagnostic(
      diagnostic: Diagnostic,
      pcDiags: List[Diagnostic],
  ): Boolean = {
    pcDiags.exists { pc =>
      pc.getSeverity == diagnostic.getSeverity &&
      pc.getRange.overlapsWith(diagnostic.getRange)
    }
  }

  private def publishDiagnosticsBuffer(): Unit = {
    clearDiagnosticsBuffer().foreach { path => publishDiagnostics(path) }
  }

  // Adjust positions for type errors for changes in the open buffer.
  // Only needed when merging syntax errors with type errors.
  def toFreshDiagnostic(
      path: AbsolutePath,
      d: Diagnostic,
      fallbackToNearest: Boolean = true,
  ): Option[Diagnostic] = {
    val snapshot = snapshots.get(path)
    snapshot match {
      case Some(snapshot) =>
        val edit =
          buffers.tokenEditDistance(path, snapshot.value, scalaVersionSelector)
        val result = edit
          .toRevised(
            range = d.getRange,
            adjustWithinToken = shouldAdjustWithinToken(d),
            fallbackToNearest = fallbackToNearest,
          )
          .map { range =>
            val ld = new l.Diagnostic(
              range,
              d.getMessageAsString,
              d.getSeverity,
              d.getSource,
            )
            // Scala 3 sets the diagnostic code to -1 for NoExplanation Messages. Ideally
            // this will change and we won't need this check in the future, but for now
            // let's not forward them, since they are not valid for all clients.
            val isScala3NoExplanationDiag = d.getCode() != null && d
              .getCode()
              .isLeft() && d.getCode().getLeft() == "-1"
            if (!isScala3NoExplanationDiag) ld.setCode(d.getCode())

            ld.setTags(d.getTags())
            ld.setRelatedInformation(d.getRelatedInformation)
            ld.setCodeDescription(d.getCodeDescription())
            adjustedDiagnosticData(d, edit)
              .foreach(newData => ld.setData(newData))
            ld
          }
        if (result.isEmpty) {
          d.getRange.toMeta(snapshot).foreach { pos =>
            val message = pos.formatMessage(
              s"stale ${d.getSource} ${d.getSeverity.toString.toLowerCase()}",
              d.getMessageAsString,
            )
            scribe.info(message)
          }
        }
        result

      case None =>
        Some(d)
    }
  }

  private def clearDiagnosticsBuffer(): Iterable[AbsolutePath] = {
    val toPublish = mutable.Set.empty[AbsolutePath]
    var path = diagnosticsBuffer.poll()
    while (path != null) {
      val _ = toPublish.add(path)
      path = diagnosticsBuffer.poll()
    }
    toPublish
  }

  private def adjustedDiagnosticData(
      diagnostic: l.Diagnostic,
      edit: TokenEditDistance,
  ): Option[Object] =
    diagnostic match {
      case DiagnosticData(DiagnosticData.LegacyTextEdit(textEdit)) =>
        edit
          .toRevised(
            textEdit,
            shouldAdjustWithinToken(diagnostic),
            fallbackToNearest = false,
          )
          .map(_.toJsonObject)
      case DiagnosticData(DiagnosticData.BspActions(scalaDiagnostic)) =>
        edit
          .toRevised(
            scalaDiagnostic,
            shouldAdjustWithinToken(diagnostic),
            fallbackToNearest = false,
          )
          .map(_.toJsonObject)
      case _ => Some(diagnostic.getData())
    }

  private def shouldAdjustWithinToken(diagnostic: l.Diagnostic): Boolean =
    diagnostic.getSource() == "scala-cli"
}
