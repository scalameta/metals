package scala.meta.internal.metals.debug

import scala.concurrent.Future

final case class Stoppage(frame: StackFrame, cause: Stoppage.Cause)

object Stoppage {

  enum Cause {
    case Breakpoint, Step
    case Other(name: String)
  }

  trait Handler {
    def apply(stoppage: Stoppage): DebugStep
    def shutdown: Future[Unit]
  }

  object Handler {
    case object Continue extends Handler {
      override def apply(stoppage: Stoppage): DebugStep = DebugStep.Continue
      override def shutdown: Future[Unit] = Future.unit
    }

    case object Fail extends Handler {
      override def apply(stoppage: Stoppage): DebugStep = {
        val error = s"Unexpected stoppage: $stoppage"
        throw new IllegalStateException(error)
      }
      override def shutdown: Future[Unit] = Future.unit
    }
  }
}
