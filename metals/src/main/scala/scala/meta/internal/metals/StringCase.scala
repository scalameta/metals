package scala.meta.internal.metals

object StringCase {
  private val Kebab = "-([a-z])".r
  private val Camel = "([A-Z])".r
  def kebabToCamel(kebab: String): String = {
    val m = Kebab.pattern.matcher(kebab)
    val sb = new StringBuffer
    while (m.find()) {
      m.appendReplacement(
        sb,
        s"${m.group().charAt(1).toUpper}${m.group().substring(2)}",
      ): Unit
    }
    m.appendTail(sb)
    sb.toString
  }

  def camelToKebab(camel: String): String = {
    val m = Camel.pattern.matcher(camel)
    val sb = new StringBuffer
    while (m.find()) {
      m.appendReplacement(sb, "-" + m.group().toLowerCase()): Unit
    }
    m.appendTail(sb)
    sb.toString
  }

}
