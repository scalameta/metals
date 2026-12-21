package scala.meta.internal.metals.mcp

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardOpenOption

import scala.util.Try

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
final class BuildImportLog(logFile: AbsolutePath) {

  /**
   * Current end of the log. Pass the result to [[outputSince]] after the
   * import finishes.
   */
  def mark(): Long =
    if (logFile.exists) Try(Files.size(logFile.toNIO)).getOrElse(0L) else 0L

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
        val channel =
          Files.newByteChannel(logFile.toNIO, StandardOpenOption.READ)
        try {
          channel.position(start)
          val buffer = java.nio.ByteBuffer.allocate((size - start).toInt)
          while (buffer.hasRemaining && channel.read(buffer) >= 0) {}
          new String(
            buffer.array(),
            0,
            buffer.position(),
            StandardCharsets.UTF_8,
          )
        } finally channel.close()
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
  val MaxReportedLines = 2000

  def forWorkspace(workspace: AbsolutePath): BuildImportLog =
    new BuildImportLog(workspace.resolve(Directories.log))
}
