package scala.meta.internal.metals.config

enum CompilerProgressConfig {
  case Enabled, Disabled

  def isEnabled: Boolean = this == Enabled
  def isDisabled: Boolean = this == Disabled
}
