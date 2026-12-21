package scala.meta.internal.metals.mcp

import scala.meta.internal.metals.doctor.DoctorFolderResults
import scala.meta.internal.metals.doctor.DoctorStatus
import scala.meta.internal.metals.doctor.DoctorTargetInfo
import scala.meta.internal.metals.doctor.ErrorReportInfo

/**
 * Renders the results of the Metals Doctor as plain text meant for LLMs.
 *
 * Everything the Doctor knows is printed: the build tool and build server
 * state, every build target with the status of each feature, the recommended
 * fixes and the error reports.
 */
object McpDoctorPrinter {

  def print(results: DoctorFolderResults): String = {
    val sections = List(
      header(results),
      messages(results),
      targets(results),
      errorReports(results.errorReports),
    ).filter(_.nonEmpty)
    sections.mkString("\n\n")
  }

  private def header(results: DoctorFolderResults): String = {
    val h = results.header
    val lines = List(
      Some(s"Workspace folder: ${results.folder}"),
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

  private def targets(results: DoctorFolderResults): String =
    results.targets.filter(_.nonEmpty) match {
      case None => ""
      case Some(targets) =>
        val (broken, healthy) = targets.partition(hasProblem)
        val brokenSection =
          if (broken.isEmpty) ""
          else
            s"## Build targets with problems (${broken.size})\n" +
              broken.map(target).mkString("\n\n")
        val healthySection =
          if (healthy.isEmpty) ""
          else
            s"## Healthy build targets (${healthy.size})\n" +
              healthy.map(_.name).map(name => s"- $name").mkString("\n")
        List(brokenSection, healthySection).filter(_.nonEmpty).mkString("\n\n")
    }

  private def hasProblem(target: DoctorTargetInfo): Boolean =
    target.recommenedFix.nonEmpty || !allStatuses(target).forall(_.isCorrect)

  private def allStatuses(target: DoctorTargetInfo): List[DoctorStatus] =
    List(
      target.compilationStatus,
      target.diagnosticsStatus,
      target.interactiveStatus,
      target.indexesStatus,
      target.debuggingStatus,
      target.javaStatus,
    )

  private def target(target: DoctorTargetInfo): String = {
    val location = target.baseDirectory.map(dir => s", $dir").getOrElse("")
    val statuses = List(
      "compilation" -> target.compilationStatus,
      "diagnostics" -> target.diagnosticsStatus,
      "interactive features" -> target.interactiveStatus,
      "semanticdb" -> target.indexesStatus,
      "debugging" -> target.debuggingStatus,
      "java support" -> target.javaStatus,
    ).map { case (feature, status) => s"  - $feature: ${statusName(status)}" }
    val recommendation =
      if (target.recommenedFix.isEmpty) ""
      else s"\n  Recommendation: ${target.recommenedFix}"
    s"### ${target.name} (${target.targetType}$location)\n" +
      statuses.mkString("\n") + recommendation
  }

  private def statusName(status: DoctorStatus): String =
    if (status == DoctorStatus.check) "ok"
    else if (status == DoctorStatus.error) "ERROR"
    else if (status == DoctorStatus.alert) "WARNING"
    else if (status == DoctorStatus.info) "info"
    else status.explanation.trim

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
