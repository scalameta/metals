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
    val mark = log.mark()
    assertEquals(mark, BuildImportLog.Mark(0L, None))
    assertEquals(log.outputSince(mark, 10), None)
  }

  test("treats-replaced-log-as-new") {
    withLog("old log\n") { (file, log) =>
      val mark = log.mark()
      assume(mark.fileKey.nonEmpty, "the file system has no file identity")
      Files.move(file.toNIO, file.toNIO.resolveSibling("metals.log.old"))
      Files.writeString(file.toNIO, "fatal: boom, longer than the old log\n")
      assertEquals(
        log.outputSince(mark, 10),
        Some("fatal: boom, longer than the old log"),
      )
    }
  }

  test("keeps-only-the-tail-of-a-huge-output") {
    withLog("") { (file, log) =>
      val mark = log.mark()
      val lines = 200000
      append(file, (1 to lines).map(i => s"line $i").mkString("", "\n", "\n"))
      assertEquals(
        log.outputSince(mark, 2),
        Some(
          s"... (${lines - 2} earlier lines omitted)\nline ${lines - 1}\nline $lines"
        ),
      )
    }
  }
}
