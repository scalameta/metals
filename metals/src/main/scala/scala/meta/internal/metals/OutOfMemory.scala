package scala.meta.internal.metals

import scala.annotation.tailrec

/**
 * Helpers for reporting an `OutOfMemoryError` to the user. The error must never
 * be swallowed: code that catches it has to throw it further.
 */
object OutOfMemory {
  private val maxCauseDepth = 20

  /** Matches exceptions caused by an `OutOfMemoryError`. */
  def unapply(error: Throwable): Option[OutOfMemoryError] = {
    @tailrec
    def loop(current: Throwable, depth: Int): Option[OutOfMemoryError] =
      current match {
        case null => None
        case oom: OutOfMemoryError => Some(oom)
        case _ if depth >= maxCauseDepth => None
        case other => loop(other.getCause, depth + 1)
      }
    loop(error, 0)
  }

}
