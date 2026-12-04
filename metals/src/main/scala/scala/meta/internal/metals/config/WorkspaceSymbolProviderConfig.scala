package scala.meta.internal.metals.config

enum WorkspaceSymbolProviderConfig(name: String) {
  case MBT extends WorkspaceSymbolProviderConfig("mbt")
  case BSP extends WorkspaceSymbolProviderConfig("bsp")

  def isMBT: Boolean = this == MBT

  override def toString(): String = name
}
