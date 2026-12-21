package scala.meta.internal.metals.mcp

import scala.meta.internal.metals.BuildInfo
import scala.meta.internal.metals.doctor.Doctor
import scala.meta.internal.metals.doctor.DoctorBuildSetup
import scala.meta.internal.metals.doctor.DoctorBuildToolInfo
import scala.meta.internal.metals.doctor.DoctorFolderResults
import scala.meta.internal.metals.doctor.DoctorStatus
import scala.meta.internal.metals.doctor.DoctorTargetInfo
import scala.meta.internal.metals.doctor.ErrorReportInfo

/**
 * Renders the results of the Metals Doctor as plain text meant for LLMs.
 *
 * Everything the Doctor knows is printed: the build tool and build server
 * state, every build target with the status of each feature, the recommended
 * fixes, the legend of the statuses that occur, the error reports and the
 * MCP tools to call next.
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
    val filter = target.map(_.toLowerCase)
    val selected = filter match {
      case Some(text) => allTargets.filter(_.name.toLowerCase.contains(text))
      case None => allTargets
    }
    val shown = filter match {
      case Some(_) => selected
      case None => selected.filter(hasProblem)
    }
    val reports = filter match {
      case Some(text) =>
        results.errorReports.filter(
          _.buildTarget.forall(_.toLowerCase.contains(text))
        )
      case None => results.errorReports
    }
    val sections = List(
      header(results),
      buildSetup(setup, nowMillis),
      messages(results),
      targets(target, allTargets, selected, shown, includeHealthy),
      legend(results, shown),
      errorReports(reports),
      nextSteps(results, shown, setup),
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
      if (setup.buildTools.isEmpty) List("No build tool detected")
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
      s"Build server connection: $server${state.state}$error"
    }
    val lines = tools ++ List(importLine, bloopLine, connection).flatten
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
    results.messages.filter(_.nonEmpty) match {
      case None => ""
      case Some(messages) =>
        val body = messages.map { message =>
          val recommendations =
            message.recommendations.map(r => s"  - $r").mkString("\n")
          s"${message.title}\n$recommendations"
        }
        s"## Problems\n${body.mkString("\n\n")}"
    }

  private def targets(
      filter: Option[String],
      all: Seq[DoctorTargetInfo],
      selected: Seq[DoctorTargetInfo],
      shown: Seq[DoctorTargetInfo],
      includeHealthy: Boolean,
  ): String =
    filter match {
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

  /**
   * sbt build definition targets never support debugging and get a fixed
   * recommendation about it from the Doctor. That is a known limitation, not
   * something to fix, so it must not make the target look broken.
   */
  private def hasProblem(target: DoctorTargetInfo): Boolean =
    if (isSbt(target))
      !target.compilationStatus.isCorrect ||
      (target.recommenedFix.nonEmpty &&
        target.recommenedFix != Doctor.sbtLimitationsRecommendation)
    else
      target.recommenedFix.nonEmpty ||
      !allStatuses(target).forall(_.isCorrect)

  private def allStatuses(target: DoctorTargetInfo): List[DoctorStatus] =
    List(
      target.compilationStatus,
      target.diagnosticsStatus,
      target.interactiveStatus,
      target.indexesStatus,
      target.debuggingStatus,
      target.javaStatus,
    )

  private def healthyLine(target: DoctorTargetInfo): String =
    if (isSbt(target))
      s"- ${target.name} (sbt build definition, debugging and diagnostics are not supported by design)"
    else s"- ${target.name}"

  private def target(target: DoctorTargetInfo): String = {
    val location = target.baseDirectory.map(dir => s", $dir").getOrElse("")
    val expectedForSbt = Set("diagnostics", "debugging")
    val statuses = featureStatuses(target).map { case (feature, status) =>
      val note =
        if (isSbt(target) && expectedForSbt(feature) && !status.isCorrect)
          " (expected for sbt build definitions)"
        else ""
      s"  - $feature: ${statusName(status)}$note"
    }
    val recommendation =
      if (target.recommenedFix.isEmpty) ""
      else s"\n  Recommendation: ${target.recommenedFix}"
    s"### ${target.name} (${target.targetType}, ${target.dataKind}$location)\n" +
      statuses.mkString("\n") + recommendation
  }

  /**
   * The order matches the order of `DoctorFolderResults.explanations`.
   */
  private def featureStatuses(
      target: DoctorTargetInfo
  ): List[(String, DoctorStatus)] =
    List(
      "compilation" -> target.compilationStatus,
      "diagnostics" -> target.diagnosticsStatus,
      "interactive features" -> target.interactiveStatus,
      "semanticdb" -> target.indexesStatus,
      "debugging" -> target.debuggingStatus,
      "java support" -> target.javaStatus,
    )

  private val statusesByName: List[DoctorStatus] =
    List(
      DoctorStatus.check,
      DoctorStatus.error,
      DoctorStatus.alert,
      DoctorStatus.info,
    )

  private def statusName(status: DoctorStatus): String =
    if (status == DoctorStatus.check) "ok"
    else if (status == DoctorStatus.error) "ERROR"
    else if (status == DoctorStatus.alert) "WARNING"
    else if (status == DoctorStatus.info) "info"
    else status.explanation.trim

  /**
   * Explains only the statuses that occur among the printed targets, in
   * words instead of the icons the Doctor uses.
   */
  private def legend(
      results: DoctorFolderResults,
      shown: Seq[DoctorTargetInfo],
  ): String = {
    val explanations = results.explanations
    val features = shown.headOption.map(featureStatuses).getOrElse(Nil)
    if (explanations.size != features.size) ""
    else {
      val blocks = for {
        ((explanation, (_, _)), index) <- explanations
          .zip(features)
          .zipWithIndex
        present = shown
          .map(featureStatuses(_)(index)._2)
          .filterNot(_.isCorrect)
          .toSet
        if present.nonEmpty
        title = explanation("title").str
        lines = explanation("explanations").arr.map(_.str).toList
        relevant = lines.flatMap(line => describe(line, present))
        if relevant.nonEmpty
      } yield s"$title\n${relevant.map(l => s"  - $l").mkString("\n")}"
      if (blocks.isEmpty) ""
      else s"## What the statuses mean\n${blocks.mkString("\n")}"
    }
  }

  private def describe(
      line: String,
      present: Set[DoctorStatus],
  ): Option[String] =
    statusesByName
      .find(status => line.trim.startsWith(status.explanation.trim))
      .filter(present)
      .map(status =>
        s"${statusName(status)} ${line.trim.stripPrefix(status.explanation.trim).trim}"
      )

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

  private def nextSteps(
      results: DoctorFolderResults,
      shown: Seq[DoctorTargetInfo],
      setup: DoctorBuildSetup,
  ): String = {
    val serverDown = results.header.isBuildServerResponsive.contains(false)
    val noTargets = results.targets.forall(_.isEmpty)
    val failing = shown.filter(_.compilationStatus == DoctorStatus.error)
    val blocked = shown.filter(_.compilationStatus == DoctorStatus.alert)
    val withRecommendation = shown.filter(_.recommenedFix.nonEmpty)
    val mentionsImport = withRecommendation.exists(
      _.recommenedFix.toLowerCase.contains("import")
    )
    val failedImport = setup.lastImport.filter(last =>
      Set("Failed", "Cancelled", "Rejected").contains(last.status)
    )
    val steps = List(
      failedImport.map { last =>
        if (last.buildFilesChanged.contains(true))
          s"The last import ${last.status.toLowerCase} and the build files changed since: call `import-build`."
        else
          s"The last import ${last.status.toLowerCase}: call `import-build` to see why it fails, the build output is in its result."
      },
      if (
        failedImport.isEmpty &&
        setup.lastImport.exists(_.buildFilesChanged.contains(true))
      )
        Some(
          "The build files changed since the last import: call `import-build`."
        )
      else None,
      setup.bloop.filterNot(_.isSupported).map { bloop =>
        s"Bloop v${bloop.version} is older than the minimum v${bloop.minimumVersion}: set `bloopVersion` in the Metals user configuration to a newer version, then call `import-build`."
      },
      if (serverDown)
        Some(
          "The build server does not respond: call `import-build` to reconnect, it returns the build output if that fails."
        )
      else None,
      if (noTargets && !serverDown)
        Some(
          "No build targets: call `import-build`, it returns the build output if the import fails."
        )
      else None,
      if (failing.nonEmpty)
        Some(
          s"Compilation fails in ${names(failing)}: call `compile-module` with that module (or `compile-full`) to get the errors, fix them in the sources."
        )
      else None,
      if (blocked.nonEmpty)
        Some(
          s"${names(blocked)} compile only in best-effort mode because of upstream errors: fix the failing modules first."
        )
      else None,
      if (withRecommendation.nonEmpty)
        Some(
          "Apply the recommendations above by editing the build files, then call `import-build`." +
            (if (mentionsImport)
               " A recommendation that says to import the build means calling `import-build`."
             else "")
        )
      else None,
    ).flatten
    if (steps.isEmpty) ""
    else
      s"## Suggested next steps\n${steps.map(s => s"- $s").mkString("\n")}\n- Call `doctor` again to verify the fix."
  }

  private def names(targets: Seq[DoctorTargetInfo]): String = {
    val shown = targets.take(5).map(t => s"`${t.name}`")
    val more =
      if (targets.size > shown.size) s" and ${targets.size - shown.size} more"
      else ""
    shown.mkString(", ") + more
  }
}
