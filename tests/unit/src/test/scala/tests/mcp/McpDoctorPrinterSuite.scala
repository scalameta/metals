package tests.mcp

import scala.meta.internal.metals.doctor.DoctorFolderHeader
import scala.meta.internal.metals.doctor.DoctorFolderResults
import scala.meta.internal.metals.doctor.DoctorMessage
import scala.meta.internal.metals.doctor.DoctorStatus
import scala.meta.internal.metals.doctor.DoctorTargetInfo
import scala.meta.internal.metals.doctor.ErrorReportInfo
import scala.meta.internal.metals.mcp.McpDoctorPrinter

import munit.FunSuite

class McpDoctorPrinterSuite extends FunSuite {

  private val header = DoctorFolderHeader(
    projectsJavaInfo = Some("Java 17"),
    buildTool = Some("Build definition is coming from sbt."),
    buildServer = "Build server currently being used is Bloop v2.0.0.",
    importBuildStatus = Some("Build import popup has been dismissed forever"),
    isBuildServerResponsive = Some(false),
  )

  private def target(
      name: String,
      compilation: DoctorStatus = DoctorStatus.check,
      fix: String = "",
  ) = DoctorTargetInfo(
    name = name,
    gotoCommand = "",
    dataKind = "scala",
    baseDirectory = Some("file:///work/" + name),
    targetType = "Scala 3.3.1",
    compilationStatus = compilation,
    diagnosticsStatus = DoctorStatus.check,
    interactiveStatus = DoctorStatus.check,
    indexesStatus = DoctorStatus.check,
    debuggingStatus = DoctorStatus.check,
    javaStatus = DoctorStatus.check,
    recommenedFix = fix,
  )

  test("prints-environment-and-splits-targets") {
    val results = DoctorFolderResults(
      folder = "app",
      header = header,
      messages = None,
      targets = Some(
        List(
          target("good"),
          target("bad", DoctorStatus.error, "Fix the compilation errors."),
        )
      ),
      explanations = Nil,
      errorReports = Nil,
    )
    val out = McpDoctorPrinter.print(results)
    assert(out.contains("Build server responsive: NO"), out)
    assert(
      out.contains("Build tool: Build definition is coming from sbt."),
      out,
    )
    assert(out.contains("Java used by the project: Java 17"), out)
    assert(out.contains("## Build targets with problems (1)"), out)
    assert(out.contains("### bad (Scala 3.3.1, file:///work/bad)"), out)
    assert(out.contains("  - compilation: ERROR"), out)
    assert(out.contains("Recommendation: Fix the compilation errors."), out)
    assert(out.contains("## Healthy build targets (1)\n- good"), out)
  }

  test("prints-problem-messages-and-error-reports") {
    val results = DoctorFolderResults(
      folder = "app",
      header = header,
      messages = Some(
        List(DoctorMessage("No build targets", List("Run import-build")))
      ),
      targets = None,
      explanations = Nil,
      errorReports = List(
        ErrorReportInfo(
          "old",
          1L,
          "file:///old",
          None,
          "",
          "metals",
        ),
        ErrorReportInfo(
          "crash",
          2L,
          "file:///crash",
          Some("bad"),
          "NPE at Foo\nat Bar",
          "bloop",
        ),
      ),
    )
    val out = McpDoctorPrinter.print(results)
    assert(
      out.contains("## Problems\nNo build targets\n  - Run import-build"),
      out,
    )
    assert(
      out.contains(
        "- crash (bloop, target bad)\n  file:///crash\n  NPE at Foo\n  at Bar"
      ),
      out,
    )
    assert(out.indexOf("- crash") < out.indexOf("- old"), out)
  }
}
