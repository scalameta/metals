package scala.meta.internal.metals.mbt

import scala.collection.mutable

import scala.meta.internal.semanticdb as s
import scala.meta.internal.semanticdb.Scala.*

/**
 * Reduces the memory footprint of a SemanticDB document by dropping data about
 * local symbols, which is only needed when a request starts in that document.
 *
 * Local classes and overriding members, such as the ones in anonymous classes, are
 * kept, since they can be implementations of global symbols.
 */
object GlobalTextDocument {

  def apply(doc: s.TextDocument): s.TextDocument = {
    // Each parsed occurrence has its own copy of the symbol, share them instead.
    val shared = mutable.HashMap.empty[String, String]
    def share(symbol: String): String = shared.getOrElseUpdate(symbol, symbol)

    val symbols =
      doc.symbols.filter(info => info.symbol.isGlobal || canImplement(info))
    val keptSymbols = symbols.map(_.symbol).toSet
    val occurrences = doc.occurrences.filter { occ =>
      occ.symbol.isGlobal || keptSymbols(occ.symbol)
    }

    doc.copy(
      symbols = symbols.map { info =>
        info.copy(
          symbol = share(info.symbol),
          overriddenSymbols = info.overriddenSymbols.map(share),
        )
      },
      occurrences =
        occurrences.map(occ => occ.copy(symbol = share(occ.symbol))),
      diagnostics = Nil,
    )
  }

  private def canImplement(info: s.SymbolInformation): Boolean =
    info.overriddenSymbols.nonEmpty || info.kind.isClass ||
      info.kind.isTrait || info.kind.isObject || info.kind.isInterface
}
