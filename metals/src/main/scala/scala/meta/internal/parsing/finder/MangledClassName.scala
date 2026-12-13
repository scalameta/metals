package scala.meta.internal.parsing.finder

import scala.collection.StringOps

/**
 * Mangled class name, like BinarySearch$Smaller$ for objects or ClassFinder$ClassKind for classes or traits.
 * a.Bar$Bar2$Bar3$VeryInnerTrait for a very nested trait.
 */
opaque type MangledClassName = String

object MangledClassName {
  def apply(value: String): MangledClassName = value

  extension (name: MangledClassName) {
    def value: String = name
    def stripSuffix(suffix: String): MangledClassName =
      StringOps(name).stripSuffix(suffix)
  }
}

/**
 * Just class name which is visible in code. Using examples provided in [[MangledClassName]]: Smaller, ClassKind, VeryInnerTrait
 */
opaque type ShortClassName = String

object ShortClassName {
  def apply(value: String): ShortClassName = value

  extension (name: ShortClassName) def value: String = name
}
