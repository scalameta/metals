package scala.meta.internal.metals

import scala.annotation.tailrec
import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.concurrent.Promise
import scala.util.control.NonFatal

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

  /**
   * Like `Future.apply`, but the future also fails when the body throws an
   * `OutOfMemoryError`, while a standard one would never be completed. The
   * error is still thrown further on the executing thread.
   */
  def future[T](body: => T)(using ec: ExecutionContext): Future[T] = {
    val promise = Promise[T]()
    ec.execute { () =>
      try promise.success(body)
      catch {
        case NonFatal(e) => promise.failure(e)
        case oom: OutOfMemoryError =>
          promise.failure(oom)
          throw oom
      }
    }
    promise.future
  }
}
