package scala.meta.internal.bsp

enum BuildChange {
  def isNone: Boolean = this == BuildChange.None
  def isFailed: Boolean = this == BuildChange.Failed
  def isReconnected: Boolean = this == BuildChange.Reconnected
  def isReloaded: Boolean = this == BuildChange.Reloaded

  case None
  case Failed
  case Reconnected
  case Reloaded
  case Cancelled
}
