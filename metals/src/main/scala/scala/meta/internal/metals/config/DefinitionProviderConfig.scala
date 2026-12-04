package scala.meta.internal.metals.config

enum DefinitionProviderConfig {
  case MBT, Protobuf, All

  def isMBT(javaSymbolLoader: JavaSymbolLoaderConfig): Boolean =
    this match {
      case MBT | All => true
      case Protobuf => javaSymbolLoader.isTurbineClasspath
    }
  def isProtobuf: Boolean = this == Protobuf || this == All
}
