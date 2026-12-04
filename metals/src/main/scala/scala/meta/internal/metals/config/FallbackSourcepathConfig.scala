package scala.meta.internal.metals.config

enum FallbackSourcepathConfig {
  case AllSources, None

  def isAllSources: Boolean = this == AllSources
  def isNone: Boolean = this == None
}
