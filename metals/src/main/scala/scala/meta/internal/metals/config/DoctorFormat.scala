package scala.meta.internal.metals.config

enum DoctorFormat {
  case Json
  case Html
}

object DoctorFormat {
  def fromString(value: String): Option[DoctorFormat] =
    value match {
      case "json" => Some(Json)
      case "html" => Some(Html)
      case _ => None
    }

}
