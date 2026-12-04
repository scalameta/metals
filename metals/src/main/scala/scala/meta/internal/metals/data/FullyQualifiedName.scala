package scala.meta.internal.metals.data

opaque type FullyQualifiedName = String

object FullyQualifiedName {
  def apply(value: String): FullyQualifiedName = value

  extension (name: FullyQualifiedName) def value: String = name
}
