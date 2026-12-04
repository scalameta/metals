package scala.meta.internal.metals.config

enum BloopJvmProperties {
  case Uninitialized, Empty
  case WithProperties(props: List[String])

  def properties: Option[List[String]] =
    this match {
      case WithProperties(props) => Some(props)
      case Uninitialized | Empty => scala.None
    }
}
