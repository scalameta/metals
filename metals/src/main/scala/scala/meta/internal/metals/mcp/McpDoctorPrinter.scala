package scala.meta.internal.metals.mcp

import java.util.Locale

import scala.meta.internal.metals.BuildInfo
import scala.meta.internal.metals.doctor.*

/**
 * Renders the results of the Metals Doctor as plain text meant for LLMs.
 *
 * The build tool and build server state, the build targets with a failing
 * compilation or a recommended fix, and the error reports are printed.
 */
object McpDoctorPrinter {

  /**
   * @param target when set, only build targets whose name contains this text
   *               (case insensitive) are printed, always in full detail
   * @param includeHealthy whether to list the names of healthy targets
   * @param setup build tools, last import and build server connection
   * @param nowMillis the current time, used to say how long ago the last
   *                  import was
   */
  def print(
      results: DoctorFolderResults,
      target: Option[String] = None,
      includeHealthy: Boolean = true,
      setup: DoctorBuildSetup = DoctorBuildSetup.empty,
      nowMillis: Long = System.currentTimeMillis(),
  ): String = {
    val allTargets = results.targets.getOrElse(Nil)
    val filter = target.map(_.toLowerCase(Locale.ROOT))
    val selected = filter match {
      case Some(text) =>
        allTargets.filter(_.name.toLowerCase(Locale.ROOT).contains(text))
      case None => allTargets
    }
    val shown = filter match {
      case Some(_) => selected
      case None => selected.filter(hasProblem)
    }
    val reports = filter match {
      case Some(text) =>
        results.errorReports.filter(
          _.buildTarget.forall(_.toLowerCase(Locale.ROOT).contains(text))
        )
      case None => results.errorReports
    }
    val sections = List(
      header(results),
      buildSetup(setup, nowMillis),
      messages(results),
      targets(target, allTargets, selected, shown, includeHealthy),
      errorReports(reports),
    ).filter(_.nonEmpty)
    sections.mkString("\n\n")
  }

  private def header(results: DoctorFolderResults): String = {
    val h = results.header
    val lines = List(
      Some(s"Workspace folder: ${results.folder}"),
      Some(
        s"Metals ${BuildInfo.metalsVersion} running on Java ${System.getProperty("java.version")} (${System.getProperty("java.home")})"
      ),
      Some(s"Build server: ${h.buildServer}"),
      h.isBuildServerResponsive.map(responsive =>
        s"Build server responsive: ${if (responsive) "yes" else "NO"}"
      ),
      h.buildTool.map(tool => s"Build tool: $tool"),
      h.importBuildStatus.map(status => s"Import: $status"),
      h.projectsJavaInfo.map(java => s"Java used by the project: $java"),
    ).flatten
    s"## Environment\n${lines.mkString("\n")}"
  }

  private def buildSetup(setup: DoctorBuildSetup, nowMillis: Long): String = {
    val tools =
      if (setup.buildTools.isEmpty && setup.buildServer.isDefined)
        List(
          "No build tool detected by Metals, the build comes from the connected build server"
        )
      else if (setup.buildTools.isEmpty) List("No build tool detected")
      else
        "Detected build tools:" ::
          setup.buildTools.map(tool => s"- ${buildTool(tool)}")
    val importLine = setup.lastImport.map { last =>
      val changed = last.buildFilesChanged match {
        case Some(true) => "build files changed since then"
        case Some(false) => "build files unchanged since then"
        case None => "could not compare with the current build files"
      }
      s"Last import: ${last.status}, ${ago(nowMillis - last.whenMillis)}; $changed"
    }
    val bloopLine = setup.bloop.map { bloop =>
      val verdict =
        if (bloop.isSupported) ""
        else " - UNSUPPORTED, older than the minimum"
      s"Bloop: v${bloop.version}, minimum supported v${bloop.minimumVersion}$verdict"
    }
    val connection = setup.bspState.map { state =>
      val server = setup.buildServer.map(s => s"$s, ").getOrElse("")
      val error = state.lastError.map(e => s"; last error: $e").getOrElse("")
      s"Build server connection: $server${state.state.description}$error"
    }
    val indexLine = setup.referenceIndex.map { index =>
      val disk =
        if (index.persistentCache) "disk cache enabled"
        else "disk cache disabled"
      s"Reference index (MBT): ${index.cachedDocuments} of at most ${index.maxCachedDocuments} semanticdb documents in memory, $disk"
    }
    val lines =
      tools ++ List(importLine, bloopLine, connection, indexLine).flatten
    if (setup == DoctorBuildSetup.empty) ""
    else s"## Build setup\n${lines.mkString("\n")}"
  }

  private def buildTool(tool: DoctorBuildToolInfo): String = {
    val version = tool.version.map(v => s" $v").getOrElse("")
    val limits = List(
      tool.minimumVersion.map(v => s"minimum $v"),
      tool.recommendedVersion.map(v => s"recommended $v"),
    ).flatten
    val support = if (limits.isEmpty) "" else s" (${limits.mkString(", ")})"
    s"${tool.name}$version$support, root ${tool.root}"
  }

  private def ago(millis: Long): String = {
    val minutes = millis.max(0) / 60000
    if (minutes < 1) "just now"
    else if (minutes < 60) s"$minutes min ago"
    else if (minutes < 60 * 48) s"${minutes / 60} h ago"
    else s"${minutes / (60 * 24)} days ago"
  }

  private def messages(results: DoctorFolderResults): String =
    results.messages
      .filter(_.nonEmpty)
      .map { messages =>
        val body = messages.map { message =>
          val recommendations =
            message.recommendations.map(r => s"  - $r").mkString("\n")
          s"${message.title}\n$recommendations"
        }
        s"## Problems\n${body.mkString("\n\n")}"
      }
      .getOrElse("")

  private def targets(
      filter: Option[String],
      all: Seq[DoctorTargetInfo],
      selected: Seq[DoctorTargetInfo],
      shown: Seq[DoctorTargetInfo],
      includeHealthy: Boolean,
  ): String = filter match {
    case Some(text) if selected.isEmpty && all.nonEmpty =>
      s"## Build targets\nNo build target matches '$text'. Available targets: ${all.map(_.name).mkString(", ")}"
    case Some(text) =>
      s"## Build targets matching '$text' (${selected.size})\n" +
        selected.map(target).mkString("\n\n")
    case None =>
      val healthy = selected.filterNot(hasProblem)
      val brokenSection =
        if (shown.isEmpty) ""
        else
          s"## Build targets with problems (${shown.size})\n" +
            shown.map(target).mkString("\n\n")
      val healthySection =
        if (healthy.isEmpty || !includeHealthy) ""
        else
          s"## Healthy build targets (${healthy.size})\n" +
            healthy.map(healthyLine).mkString("\n")
      List(brokenSection, healthySection).filter(_.nonEmpty).mkString("\n\n")
  }

  private def isSbt(target: DoctorTargetInfo): Boolean =
    target.targetType.startsWith("sbt ")

  private def hasActionableRecommendation(target: DoctorTargetInfo): Boolean =
    target.recommenedFix.nonEmpty &&
      target.recommenedFix != Doctor.sbtLimitationsRecommendation

  private def hasProblem(target: DoctorTargetInfo): Boolean =
    !target.compilationStatus.isCorrect || hasActionableRecommendation(target)

  private def healthyLine(target: DoctorTargetInfo): String =
    if (isSbt(target))
      s"- ${target.name} (sbt build definition, debugging and diagnostics are not supported by design)"
    else s"- ${target.name}"

  private def target(target: DoctorTargetInfo): String = {
    val location = target.baseDirectory.map(dir => s", $dir").getOrElse("")
    val compilation = target.compilationStatus match {
      case DoctorStatus.error => "\n  Compilation fails"
      case DoctorStatus.alert =>
        "\n  Compiled in best-effort mode because of failing upstream modules"
      case _ => ""
    }
    val recommendation =
      if (hasActionableRecommendation(target))
        s"\n  Recommendation: ${target.recommenedFix}"
      else ""
    s"### ${target.name} (${target.targetType}, ${target.dataKind}$location)" +
      compilation + recommendation
  }

  private def errorReports(reports: List[ErrorReportInfo]): String =
    if (reports.isEmpty) ""
    else {
      val body = reports.sortBy(-_.timestamp).map { report =>
        val target = report.buildTarget.map(t => s", target $t").getOrElse("")
        val summary =
          if (report.shortSummary.isEmpty) ""
          else s"\n  ${report.shortSummary.linesIterator.mkString("\n  ")}"
        s"- ${report.name} (${report.errorReportType}$target)\n  ${report.uri}$summary"
      }
      s"## Error reports (${reports.size}, newest first)\n${body.mkString("\n")}"
    }
}
