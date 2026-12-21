package tests.mcp

import java.nio.file.Files
import java.nio.file.StandardOpenOption

import scala.meta.internal.metals.mcp.BuildImportLog
import scala.meta.io.AbsolutePath

import munit.FunSuite

class BuildImportLogSuite extends FunSuite {

  private def withLog(
      initial: String
  )(f: (AbsolutePath, BuildImportLog) => Unit): Unit = {
    val dir = Files.createTempDirectory("build-import-log")
    val file = AbsolutePath(dir.resolve("metals.log"))
    Files.writeString(file.toNIO, initial)
    f(file, new BuildImportLog(file))
  }

  private def append(file: AbsolutePath, text: String): Unit =
    Files.writeString(file.toNIO, text, StandardOpenOption.APPEND)

  test("returns-only-lines-written-after-mark") {
    withLog("old line\n") { (file, log) =>
      val mark = log.mark()
      append(file, "error: not found: value foo\n\nsbt failed\n")
      assertEquals(
        log.outputSince(mark, 10),
        Some("error: not found: value foo\nsbt failed"),
      )
    }
  }

  test("none-when-nothing-written") {
    withLog("old line\n") { (_, log) =>
      assertEquals(log.outputSince(log.mark(), 10), None)
    }
  }

  test("keeps-last-lines-and-reports-omitted") {
    withLog("") { (file, log) =>
      val mark = log.mark()
      append(file, (1 to 5).map(i => s"line $i").mkString("", "\n", "\n"))
      assertEquals(
        log.outputSince(mark, 2),
        Some("... (3 earlier lines omitted)\nline 4\nline 5"),
      )
    }
  }

  test("treats-truncated-log-as-new") {
    withLog("a long previous content\n") { (file, log) =>
      val mark = log.mark()
      Files.writeString(file.toNIO, "fresh\n")
      assertEquals(log.outputSince(mark, 10), Some("fresh"))
    }
  }

  test("none-when-log-missing") {
    val dir = Files.createTempDirectory("build-import-log")
    val log = new BuildImportLog(AbsolutePath(dir.resolve("missing.log")))
    assertEquals(log.mark(), 0L)
    assertEquals(log.outputSince(0L, 10), None)
  }
}
