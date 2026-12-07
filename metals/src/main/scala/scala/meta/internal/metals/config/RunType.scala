package scala.meta.internal.metals.config

enum RunType {
  case Run
  case RunOrTestFile
  case TestFile
  case TestTarget
  case RunClosest
}

object RunType {
  def fromString(string: String): Option[RunType] = {
    string match {
      case "run" => Some(Run)
      case "runOrTestFile" => Some(RunOrTestFile)
      case "testFile" => Some(TestFile)
      case "testTarget" => Some(TestTarget)
      case "runClosest" => Some(RunClosest)
      case _ => None
    }
  }

  case class UnknownRunTypeException(runType: String)
      extends Exception(s"Received invalid runType: ${runType}.")
}
