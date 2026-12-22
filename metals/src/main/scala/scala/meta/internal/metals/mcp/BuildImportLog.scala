package scala.meta.internal.metals.mcp

import java.io.BufferedReader
import java.io.InputStreamReader
import java.nio.channels.Channels
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.ArrayDeque

import scala.util.Try
import scala.util.Using

import scala.meta.internal.metals.Directories
import scala.meta.io.AbsolutePath

/**
 * Captures the part of `.metals/metals.log` written during a single build
 * import, so a failed import can be reported with its actual cause (sbt/Bloop
 * output, build.sbt errors) instead of only "failed".
 *
 * Build tool output is forwarded to the Metals log, hence the log is the
 * single place where the reason of a failure is available.
 */
final class BuildImportLog(private val logFile: AbsolutePath) extends AnyVal {
  import BuildImportLog.Mark
  import BuildImportLog.fileKey

  /**
   * Current end of the log. Pass the result to [[outputSince]] after the
   * import finishes.
   */
  def mark(): Mark =
    Try(Files.readAttributes(logFile.toNIO, classOf[BasicFileAttributes]))
      .map(attributes => Mark(attributes.size(), fileKey(attributes)))
      .getOrElse(Mark(0L, None))

  /**
   * The last `maxLines` lines written after `mark`, or `None` if nothing
   * was written. If the log was truncated or replaced (rotated) in the
   * meantime, the whole file is considered new.
   *
   * Only the last `maxLines` lines are kept in memory, however much the
   * import has written.
   */
  def outputSince(mark: Mark, maxLines: Int): Option[String] =
    Try {
      val attributes =
        Files.readAttributes(logFile.toNIO, classOf[BasicFileAttributes])
      val replaced =
        mark.fileKey.exists(key => fileKey(attributes).exists(_ != key))
      val start =
        if (replaced || attributes.size() < mark.offset) 0L else mark.offset
      readTail(start, maxLines)
    }.toOption.flatten

  private def readTail(start: Long, maxLines: Int): Option[String] =
    Using.resource(
      Files.newByteChannel(logFile.toNIO, StandardOpenOption.READ)
    ) { channel =>
      // The log may have been replaced after its attributes were read, so the
      // size of the file that is actually read decides if the mark still fits
      channel.position(if (channel.size() < start) 0L else start)
      val reader = new BufferedReader(
        new InputStreamReader(
          Channels.newInputStream(channel),
          StandardCharsets.UTF_8,
        )
      )
      val tail = new ArrayDeque[String]()
      var total = 0L
      reader.lines().forEach { line =>
        if (line.trim.nonEmpty) {
          total += 1
          if (tail.size() >= maxLines) tail.removeFirst()
          tail.addLast(line)
        }
      }
      if (total == 0) None
      else {
        val omitted = total - tail.size()
        val header =
          if (omitted > 0) s"... ($omitted earlier lines omitted)\n" else ""
        Some(header + String.join("\n", tail))
      }
    }
}

object BuildImportLog {
  final val MaxReportedLines = 2000

  /**
   * A position in the log.
   *
   * @param offset size of the log at the time of the mark
   * @param fileKey identity of the log file, if the file system has one, used
   *                to notice that the log was replaced by a new file
   */
  final case class Mark(offset: Long, fileKey: Option[String])

  // `BasicFileAttributes.fileKey` is an untyped object, its only contract is
  // `equals` and `toString`, so the text is what is kept.
  private def fileKey(attributes: BasicFileAttributes): Option[String] =
    Option(attributes.fileKey()).map(_.toString)

  def forWorkspace(workspace: AbsolutePath): BuildImportLog =
    new BuildImportLog(workspace.resolve(Directories.log))
}
