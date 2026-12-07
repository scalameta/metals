package scala.meta.internal.metals.config

enum JavaSymbolLoaderConfig(name: String) {
  case TurbineClasspath extends JavaSymbolLoaderConfig("turbine-classpath")
  case JavacSourcepath extends JavaSymbolLoaderConfig("javac-sourcepath")

  override def toString: String = name
  def isTurbineClasspath: Boolean = this == TurbineClasspath
  def isJavacSourcepath: Boolean = this == JavacSourcepath
}
