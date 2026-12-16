package tests

import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.Optional
import java.util.function.Supplier

import scala.meta.Dialect
import scala.meta.dialects
import scala.meta.internal.metals.MetalsEnrichments.*
import scala.meta.internal.metals.ReportContext
import scala.meta.internal.metals.Reporter
import scala.meta.internal.metals.utils.TimestampedFile
import scala.meta.internal.mtags.Mtags
import scala.meta.internal.mtags.ResolvedOverriddenSymbol
import scala.meta.internal.mtags.ToplevelMember
import scala.meta.internal.mtags.UnresolvedOverriddenSymbol
import scala.meta.io.AbsolutePath
import scala.meta.pc.reports.Report

import munit.TestOptions

abstract class BaseToplevelSuite extends BaseSuite {
  export BaseToplevelSuite.Mode
  export BaseToplevelSuite.Mode.*

  def filename: String = "Test.scala"
  def allowedModes: Set[Mode] = Set(All, Toplevel, ToplevelWithInner)

  def check(
      options: TestOptions,
      code: String,
      expected: List[String],
      mode: Mode = Toplevel,
      dialect: Dialect = dialects.Scala3,
      errorExpected: Boolean = false,
  )(using munit.Location): Unit = {
    test(options) {
      given testReportContext: TestReportContext = new TestReportContext()
      val mtags = new Mtags()
      if (!allowedModes(mode)) {
        throw new Exception(s"Mode $mode is not allowed.")
      }
      val dir = AbsolutePath(Files.createTempDirectory("mtags"))
      val input = dir.resolve(filename)
      input.writeText(code)
      val obtained =
        mode match {
          case All | ToplevelWithInner =>
            val includeMembers = mode == All
            val (doc, overrides, toplevelMembers) =
              mtags.extendedIndexing(
                input,
                dialect,
                includeMembers,
              )
            val overriddenMap = overrides.toMap
            val types = toplevelMembers.collect {
              case ToplevelMember(symbol, _, ToplevelMember.Kind.Type) =>
                s"type $symbol"
            }
            val symbols = doc.symbols.map { symbolInfo =>
              val suffix = if (symbolInfo.isExtension) " EXT" else ""
              val symbol = symbolInfo.symbol
              overriddenMap.get(symbol) match {
                case None => s"$symbol$suffix"
                case Some(symbols) =>
                  val overridden =
                    symbols
                      .map {
                        case ResolvedOverriddenSymbol(symbol) => symbol
                        case UnresolvedOverriddenSymbol(name) => name
                      }
                      .mkString(", ")
                  s"$symbol$suffix -> $overridden"
              }
            }
            symbols ++ types
          case Toplevel =>
            mtags.topLevelSymbols(input, dialect)
        }
      input.delete()
      dir.delete()
      assertNoDiff(
        obtained.sorted.mkString("\n"),
        expected.sorted.mkString("\n"),
      )
      if (errorExpected)
        assertEquals(
          testReportContext.reportedPaths.distinct,
          List(Some(input.toURI)),
        )
      else
        assert(
          !testReportContext.wasErrorReported(),
          "Error should not be reported",
        )
    }
  }

  def assertToplevelsNoDiff(
      obtained: List[String],
      expected: List[String],
  ): Unit = {
    assertNoDiff(obtained.sorted.mkString("\n"), expected.sorted.mkString("\n"))
  }

  class TestReportContext extends ReportContext {
    def wasErrorReported(): Boolean = wasReported
    private var wasReported = false
    var reportedPaths: List[Option[URI]] = Nil

    private val recordingReporter: Reporter = new Reporter {
      override def name: String = "test-reporter"
      override def create(
          report: Supplier[Report],
          ifVerbose: java.lang.Boolean,
      ): Optional[Path] = {
        reportedPaths = report.get().path().asScala :: reportedPaths
        Optional.empty()
      }
      override def cleanUpOldReports(
          maxReportsNumber: Int
      ): List[TimestampedFile] = Nil
      override def getReports(): List[TimestampedFile] = Nil
      override def deleteAll(): Unit = ()
    }

    override def unsanitized(): Reporter = {
      wasReported = true
      recordingReporter
    }

    override def incognito(): Reporter = {
      wasReported = true
      recordingReporter
    }

    override def bloop(): Reporter = {
      wasReported = true
      recordingReporter
    }

  }
}

object BaseToplevelSuite {
  enum Mode {
    // includeInnerClasses = false
    // includeMembers = false
    case Toplevel
    // includeInnerClasses = true
    // includeMembers = false
    case ToplevelWithInner
    // includeInnerClasses = true
    // includeMembers = true
    case All
  }
}
