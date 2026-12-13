package scala.meta.internal.metals.data

opaque type ClassName = String

object ClassName {
  def apply(value: String): ClassName = value

  extension (name: ClassName) def value: String = name
}
