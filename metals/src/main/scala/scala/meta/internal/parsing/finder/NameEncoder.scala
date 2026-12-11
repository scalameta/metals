package scala.meta.internal.parsing.finder

/**
 * Encodes Scala names the same way the compiler does when emitting class files,
 * e.g. `foo-bar` becomes `foo$minusbar`.
 *
 * Mirrors the behaviour of `scala.reflect.NameTransformer.encode`.
 */
object NameEncoder {

  private val operatorNames: Map[Char, String] = Map(
    '~' -> "$tilde",
    '=' -> "$eq",
    '<' -> "$less",
    '>' -> "$greater",
    '!' -> "$bang",
    '#' -> "$hash",
    '%' -> "$percent",
    '^' -> "$up",
    '&' -> "$amp",
    '|' -> "$bar",
    '*' -> "$times",
    '/' -> "$div",
    '+' -> "$plus",
    '-' -> "$minus",
    ':' -> "$colon",
    '\\' -> "$bslash",
    '?' -> "$qmark",
    '@' -> "$at",
  )

  def encode(name: String): String =
    name.flatMap { char =>
      operatorNames.get(char) match {
        case Some(encoded) => encoded
        case None if !Character.isJavaIdentifierPart(char) =>
          f"$$u${char.toInt}%04X"
        case None => char.toString
      }
    }
}
