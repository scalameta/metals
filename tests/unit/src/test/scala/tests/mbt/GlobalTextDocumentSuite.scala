package tests.mbt

import scala.meta.internal.metals.mbt.GlobalTextDocument
import scala.meta.internal.semanticdb as s
import scala.meta.internal.semanticdb.SymbolInformation.Kind
import scala.meta.internal.semanticdb.SymbolOccurrence.Role

import tests.BaseSuite

class GlobalTextDocumentSuite extends BaseSuite {

  private def occ(
      symbol: String,
      start: Int,
      end: Int,
      line: Int = 0,
      role: Role = Role.REFERENCE,
  ): s.SymbolOccurrence =
    s.SymbolOccurrence(Some(s.Range(line, start, line, end)), symbol, role)

  test("drop-locals") {
    val doc = s.TextDocument(
      uri = "a/A.scala",
      md5 = "md5",
      text = "text",
      language = s.Language.SCALA,
      occurrences = Seq(occ("a/A.", 0, 1), occ("local0", 4, 9)),
      symbols = Seq(
        s.SymbolInformation("a/A.", kind = Kind.OBJECT),
        s.SymbolInformation("local0", kind = Kind.LOCAL),
      ),
      synthetics = Seq(s.Synthetic(Some(s.Range(0, 0, 0, 1)))),
    )
    assertEquals(
      GlobalTextDocument(doc),
      doc.copy(
        occurrences = doc.occurrences.take(1),
        symbols = doc.symbols.take(1),
      ),
    )
  }

  test("keep-local-implementations") {
    val doc = s.TextDocument(
      occurrences = Seq(
        occ("local0", 0, 1, role = Role.DEFINITION),
        occ("local1", 0, 1, line = 1, role = Role.DEFINITION),
        occ("local2", 0, 1, line = 2, role = Role.DEFINITION),
      ),
      symbols = Seq(
        s.SymbolInformation("local0", kind = Kind.CLASS),
        s.SymbolInformation(
          "local1",
          kind = Kind.METHOD,
          overriddenSymbols = Seq("a/Animal#makeSound()."),
        ),
        s.SymbolInformation("local2", kind = Kind.LOCAL),
      ),
    )
    val reduced = GlobalTextDocument(doc)
    assertEquals(reduced.symbols, doc.symbols.take(2))
    assertEquals(reduced.occurrences, doc.occurrences.take(2))
  }
}
