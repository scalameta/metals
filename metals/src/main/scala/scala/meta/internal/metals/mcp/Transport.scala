package scala.meta.internal.metals.mcp

enum Transport {
  case Http
  case Stdio
}

object Transport {
  def fromString(s: String): Option[Transport] =
    s.toLowerCase match {
      case "http" => Some(Http)
      case "stdio" => Some(Stdio)
      case _ => None
    }
}
