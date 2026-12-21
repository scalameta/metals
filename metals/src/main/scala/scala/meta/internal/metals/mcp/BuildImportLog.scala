package scala.meta.internal.metals.mcp

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardOpenOption

import scala.util.Try
import scala.util.Using
import scala.util.control.NonFatal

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

  /**
   * Current end of the log. Pass the result to [[outputSince]] after the
   * import finishes.
   */
  def mark(): Long = try {
    require(logFile.exists)
    Files.size(logFile.toNIO)
  } catch case NonFatal(_) => 0

  /**
   * The last `maxLines` lines written after `mark`, or `None` if nothing
   * was written. If the log was truncated or rotated in the meantime, the
   * whole file is considered new.
   */
  def outputSince(mark: Long, maxLines: Int): Option[String] =
    if (!logFile.exists) None
    else {
      val written = Try {
        val size = Files.size(logFile.toNIO)
        val start = if (size < mark) 0L else mark
        Using.resource(
          Files.newByteChannel(logFile.toNIO, StandardOpenOption.READ)
        ) { channel =>
          channel.position(start)
          val buffer = java.nio.ByteBuffer.allocate((size - start).toInt)
          while (buffer.hasRemaining && channel.read(buffer) >= 0) {}
          new String(
            buffer.array(),
            0,
            buffer.position(),
            StandardCharsets.UTF_8,
          )
        }
      }.toOption
      written
        .map(_.linesIterator.filter(_.trim.nonEmpty).toVector)
        .filter(_.nonEmpty)
        .map { lines =>
          val tail = lines.takeRight(maxLines)
          val omitted = lines.size - tail.size
          val header =
            if (omitted > 0) s"... ($omitted earlier lines omitted)\n" else ""
          header + tail.mkString("\n")
        }
    }
}

object BuildImportLog {
  final val MaxReportedLines = 2000

  def forWorkspace(workspace: AbsolutePath): BuildImportLog =
    new BuildImportLog(workspace.resolve(Directories.log))
}
