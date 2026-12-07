package scala.meta.internal.bsp

import scala.meta.internal.process.ExitCodes

enum BspConfigGenerationStatus {
  case Generated, Cancelled

  /** The build tool tried to generate the bsp config and exited with an error. */
  case FailedWithExitCode(exitCode: Int)

  /**
   * We failed without running the build tool, for example because we can see
   * that the build tool is too old.
   */
  case Failed(message: String)
}

object BspConfigGenerationStatus {
  def fromExitCode(exit: Int): BspConfigGenerationStatus = exit match {
    case ExitCodes.Success => Generated
    case ExitCodes.Cancel => Cancelled
    case result => FailedWithExitCode(result)
  }
}
