package scala.meta.internal.metals.config

enum StatusBarState {
  case On
  case Off
  case ShowMessage
  case LogMessage
}

object StatusBarState {
  def fromString(value: String): Option[StatusBarState] =
    value match {
      case "on" => Some(On)
      case "off" => Some(Off)
      case "show-message" => Some(ShowMessage)
      case "log-message" => Some(LogMessage)
      case _ => None
    }

}
