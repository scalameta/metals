package scala.meta.internal.metals.config

enum ReferenceProviderConfig {
  case BSP, MBT

  def isBsp: Boolean = this == BSP
  def isMbt: Boolean = this == MBT
}
