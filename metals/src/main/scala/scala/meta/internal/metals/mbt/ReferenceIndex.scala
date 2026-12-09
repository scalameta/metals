package scala.meta.internal.metals.mbt

import scala.collection.mutable

import scala.meta.internal.semanticdb as s
import scala.meta.internal.semanticdb.Scala.*

/** Global occurrences of an external reference candidate, in document order. */
private[mbt] final class ReferenceIndex private (
    val document: s.TextDocument,
    symbols: Array[String],
    entries: Array[Int],
) {
  def foreachMatch(matches: Map[String, String], includeDefinition: Boolean)(
      consume: (String, String, s.Range) => Unit
  ): Unit = {
    // Resolve each distinct symbol once per query.
    val matched = symbols.map(symbol => matches.getOrElse(symbol, null))
    var i = 0
    while (i < entries.length) {
      val id = entries(i)
      val symbolId = if (id < 0) ~id else id
      val original = matched(symbolId)
      if (original != null && (id >= 0 || includeDefinition)) {
        consume(
          original,
          symbols(symbolId),
          s.Range(
            entries(i + 1),
            entries(i + 2),
            entries(i + 3),
            entries(i + 4),
          ),
        )
      }
      i += 5
    }
  }
}

private[mbt] object ReferenceIndex {
  def apply(doc: s.TextDocument): ReferenceIndex = {
    val ids = mutable.LinkedHashMap.empty[String, Int]
    val entries = Array.newBuilder[Int]
    doc.occurrences.foreach { occ =>
      if (occ.symbol.isGlobal) occ.range.foreach { range =>
        val id = ids.getOrElseUpdate(occ.symbol, ids.size)
        // A complemented ID marks a definition without a separate role array.
        entries += (if (occ.role.isDefinition) ~id else id)
        entries += range.startLine
        entries += range.startCharacter
        entries += range.endLine
        entries += range.endCharacter
      }
    }
    val header = s.TextDocument(
      uri = doc.uri,
      md5 = doc.md5,
      text = doc.text,
      language = doc.language,
      synthetics = doc.synthetics,
    )
    new ReferenceIndex(header, ids.keys.toArray, entries.result())
  }
}
