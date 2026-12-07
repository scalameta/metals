package scala.meta.internal.metals.config

enum FallbackClasspathConfig {
  case Default, All3rdparty, Guessed, Mbt, None

  def isAll3rdparty: Boolean = this == Default || this == All3rdparty
  def isGuessed: Boolean = this == Guessed
  def isMbt: Boolean = this == Default || this == Mbt
}
