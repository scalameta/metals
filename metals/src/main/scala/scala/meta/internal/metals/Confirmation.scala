package scala.meta.internal.metals

enum Confirmation {
  import Confirmation.*
  def isYes: Boolean = this == Yes
  def isNo: Boolean = this == No

  case Yes
  case No
}

object Confirmation {
  def fromBoolean(isYes: Boolean): Confirmation =
    if (isYes) Yes else No
}
