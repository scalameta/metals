package tests.mcp

import scala.meta.internal.builds.Digest
import scala.meta.internal.metals.doctor.BspConnectionState
import scala.meta.internal.metals.doctor.Doctor
import scala.meta.internal.metals.doctor.DoctorBloopInfo
import scala.meta.internal.metals.doctor.DoctorBspState
import scala.meta.internal.metals.doctor.DoctorBuildSetup
import scala.meta.internal.metals.doctor.DoctorBuildToolInfo
import scala.meta.internal.metals.doctor.DoctorExplanation
import scala.meta.internal.metals.doctor.DoctorFolderHeader
import scala.meta.internal.metals.doctor.DoctorFolderResults
import scala.meta.internal.metals.doctor.DoctorLastImport
import scala.meta.internal.metals.doctor.DoctorMessage
import scala.meta.internal.metals.doctor.DoctorReferenceIndex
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
      targetType: String = "Scala 3.3.1",
      debugging: DoctorStatus = DoctorStatus.check,
  ) = DoctorTargetInfo(
    name = name,
    gotoCommand = "",
    dataKind = "scala",
    baseDirectory = Some("file:///work/" + name),
    targetType = targetType,
    compilationStatus = compilation,
    diagnosticsStatus = DoctorStatus.check,
    interactiveStatus = DoctorStatus.check,
    indexesStatus = DoctorStatus.check,
    debuggingStatus = debugging,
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
    assert(out.contains("### bad (Scala 3.3.1, scala, file:///work/bad)"), out)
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

  private def explanationsFor(targets: List[DoctorTargetInfo]) =
    List(
      DoctorExplanation.CompilationStatus.toJson(targets),
      DoctorExplanation.Diagnostics.toJson(targets),
      DoctorExplanation.Interactive.toJson(targets),
      DoctorExplanation.SemanticDB(false).toJson(targets),
      DoctorExplanation.Debugging.toJson(targets),
      DoctorExplanation.JavaSupport.toJson(targets),
    )

  private def resultsWith(
      targets: List[DoctorTargetInfo],
      folderHeader: DoctorFolderHeader = header,
  ) = DoctorFolderResults(
    "app",
    folderHeader,
    None,
    Some(targets),
    explanationsFor(targets),
    Nil,
  )

  private val sbtTarget = target(
    "app-build",
    targetType = "sbt 1.10.0",
    fix = Doctor.sbtLimitationsRecommendation,
    debugging = DoctorStatus.error,
  )

  test("sbt-build-definition-limitations-are-not-problems") {
    val healthyServer = header.copy(isBuildServerResponsive = Some(true))
    val out =
      McpDoctorPrinter.print(resultsWith(List(sbtTarget), healthyServer))
    assert(!out.contains("## Build targets with problems"), out)
    assert(out.contains("## Healthy build targets (1)"), out)
    assert(out.contains("- app-build (sbt build definition"), out)
    assert(!out.contains("Suggested next steps"), out)
  }

  test("sbt-target-with-compilation-error-is-a-problem") {
    val broken = sbtTarget.copy(compilationStatus = DoctorStatus.error)
    val out = McpDoctorPrinter.print(resultsWith(List(broken)))
    assert(out.contains("## Build targets with problems (1)"), out)
    assert(out.contains("  - debugging: ERROR (expected for sbt"), out)
    assert(out.contains("  - compilation: ERROR\n"), out)
  }

  test("sbt-target-with-other-warnings-is-a-problem") {
    val noSemanticdb = sbtTarget.copy(indexesStatus = DoctorStatus.alert)
    val out = McpDoctorPrinter.print(resultsWith(List(noSemanticdb)))
    assert(out.contains("## Build targets with problems (1)"), out)
    assert(out.contains("  - semanticdb: WARNING"), out)
  }

  test("sbt-limitation-is-not-a-suggested-step") {
    val healthyServer = header.copy(isBuildServerResponsive = Some(true))
    val out = McpDoctorPrinter.print(
      resultsWith(List(sbtTarget), healthyServer),
      target = Some("app-build"),
    )
    assert(out.contains("## Build targets matching 'app-build'"), out)
    assert(!out.contains("Suggested next steps"), out)
  }

  test("target-filter-ignores-the-process-locale") {
    val previous = java.util.Locale.getDefault
    try {
      java.util.Locale.setDefault(java.util.Locale.forLanguageTag("tr"))
      val out = McpDoctorPrinter.print(
        resultsWith(List(target("lib"))),
        target = Some("LIB"),
      )
      assert(out.contains("### lib ("), out)
    } finally java.util.Locale.setDefault(previous)
  }

  test("legend-explains-only-statuses-that-occur") {
    val bad = target("bad", DoctorStatus.error, "Fix it.")
    val out = McpDoctorPrinter.print(resultsWith(List(bad, target("good"))))
    assert(out.contains("## What the statuses mean"), out)
    assert(out.contains("Compilation status:"), out)
    assert(out.contains("  - ERROR - code isn't compiling"), out)
    assert(!out.contains("ERROR  -"), out)
    assert(!out.contains("best effort"), out)
    assert(!out.contains("Debugging (run/test"), out)
  }

  test("next-steps-name-the-tools") {
    val bad = target("bad", DoctorStatus.error, "Run import build.")
    val down = header.copy(isBuildServerResponsive = Some(false))
    val out = McpDoctorPrinter.print(resultsWith(List(bad), down))
    assert(out.contains("## Suggested next steps"), out)
    assert(
      out.contains("The build server does not respond: call `import-build`"),
      out,
    )
    assert(
      out.contains("Compilation fails in `bad`: call `compile-module`"),
      out,
    )
    assert(
      out.contains("Apply the recommendations above, then call `import-build`"),
      out,
    )
    assert(out.contains("Call `doctor` again"), out)
  }

  test("only-features-that-do-not-work-are-listed") {
    val bad = target("bad", DoctorStatus.error)
    val out = McpDoctorPrinter.print(resultsWith(List(bad)))
    assert(out.contains("  - compilation: ERROR"), out)
    assert(!out.contains("diagnostics:"), out)
    assert(!out.contains("semanticdb:"), out)
    assert(!out.contains(": ok"), out)
  }

  test("reference-index-statistics") {
    val index = DoctorReferenceIndex(12, 500, persistentCache = true)
    val out = McpDoctorPrinter.print(
      resultsWith(Nil),
      setup = setup(None, None).copy(referenceIndex = Some(index)),
    )
    assert(
      out.contains(
        "Reference index (MBT): 12 of at most 500 semanticdb documents in memory, also cached on disk"
      ),
      out,
    )
  }

  test("target-filter-prints-matches-in-full-even-if-healthy") {
    val results = resultsWith(List(target("core"), target("web")))
    val out = McpDoctorPrinter.print(results, target = Some("CORE"))
    assert(out.contains("## Build targets matching 'CORE' (1)"), out)
    assert(out.contains("### core (Scala 3.3.1, scala"), out)
    assert(!out.contains("web"), out)
    val missing = McpDoctorPrinter.print(results, target = Some("nope"))
    assert(
      missing.contains(
        "No build target matches 'nope'. Available targets: core, web"
      ),
      missing,
    )
  }

  test("include-healthy-false-hides-the-healthy-list") {
    val results = resultsWith(List(target("core")))
    val out = McpDoctorPrinter.print(results, includeHealthy = false)
    assert(!out.contains("Healthy build targets"), out)
  }

  test("header-shows-metals-and-java-versions") {
    val out = McpDoctorPrinter.print(resultsWith(Nil))
    assert(out.contains("Metals "), out)
    assert(
      out.contains(s"running on Java ${System.getProperty("java.version")}"),
      out,
    )
  }

  private val now = 10L * 60 * 60 * 1000

  private def setup(
      lastImport: Option[DoctorLastImport] = None,
      bloop: Option[DoctorBloopInfo] = None,
      bsp: DoctorBspState = DoctorBspState(BspConnectionState.Connected, None),
  ) = DoctorBuildSetup(
    List(
      DoctorBuildToolInfo(
        "sbt",
        "/work/app",
        Some("1.10.0"),
        Some("0.13.17"),
        Some("1.10.7"),
      )
    ),
    lastImport,
    Some("Bloop v2.0.1"),
    bloop,
    Some(bsp),
  )

  test("build-setup-section") {
    val last =
      DoctorLastImport(Digest.Status.Failed, now - 12 * 60 * 1000, Some(false))
    val bloop = DoctorBloopInfo("2.0.1", "2.0.17", isSupported = false)
    val bsp = DoctorBspState(
      BspConnectionState.NotResponding,
      Some("connection lost"),
    )
    val out = McpDoctorPrinter.print(
      resultsWith(Nil),
      setup = setup(Some(last), Some(bloop), bsp),
      nowMillis = now,
    )
    assert(out.contains("## Build setup\nDetected build tools:"), out)
    assert(
      out.contains(
        "- sbt 1.10.0 (minimum 0.13.17, recommended 1.10.7), root /work/app"
      ),
      out,
    )
    assert(
      out.contains(
        "Last import: Failed, 12 min ago; build files unchanged since then"
      ),
      out,
    )
    assert(
      out.contains(
        "Bloop: v2.0.1, minimum supported v2.0.17 - UNSUPPORTED, older than the minimum"
      ),
      out,
    )
    assert(
      out.contains(
        "Build server connection: Bloop v2.0.1, not responding; last error: connection lost"
      ),
      out,
    )
  }

  test("next-steps-for-failed-import-and-old-bloop") {
    val last =
      DoctorLastImport(Digest.Status.Failed, now - 60 * 1000, Some(false))
    val bloop = DoctorBloopInfo("2.0.1", "2.0.17", isSupported = false)
    val out = McpDoctorPrinter.print(
      resultsWith(Nil, header.copy(isBuildServerResponsive = Some(true))),
      setup = setup(Some(last), Some(bloop)),
      nowMillis = now,
    )
    assert(
      out.contains("The last import failed: call `import-build`."),
      out,
    )
    assert(
      out.contains("set `bloopVersion` in the Metals user configuration"),
      out,
    )
  }

  test("next-step-when-build-files-changed-since-import") {
    val last =
      DoctorLastImport(Digest.Status.Installed, now - 5 * 60 * 1000, Some(true))
    val out = McpDoctorPrinter.print(
      resultsWith(Nil, header.copy(isBuildServerResponsive = Some(true))),
      setup = setup(Some(last)),
      nowMillis = now,
    )
    assert(
      out.contains(
        "The build files changed since the last import: call `import-build`."
      ),
      out,
    )
  }

  test("no-build-setup-section-without-information") {
    val out = McpDoctorPrinter.print(resultsWith(Nil))
    assert(!out.contains("## Build setup"), out)
  }
}
