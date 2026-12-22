package kpc

import java.net.URI
import java.util
import java.util.Optional

import scala.jdk.CollectionConverters._

import scala.meta.internal.pc.EmptySymbolSearch
import scala.meta.pc.ParentSymbols
import scala.meta.pc.SymbolDocumentation
import scala.meta.pc.SymbolSearch
import scala.meta.pc.SymbolSearch.Result
import scala.meta.pc.SymbolSearchVisitor

import org.eclipse.lsp4j.Location

class KotlinDefinitionSuite extends BaseKotlinPCSuite {

  test("definition-project") {
    val result = pc.definition(at(mainPath, caret(main, "reet(u)"))).get()
    assertEquals(result.symbol, "demo/greet().")
    val List(location) = result.locations.asScala.toList
    assertEquals(location.getUri, modelPath.toUri.toString)
    assertEquals(location.getRange.getStart.getLine, 7)
  }

  test("definition-stdlib-symbol") {
    val result = pc.definition(at(mainPath, caret(main, "case()"))).get()
    assertEquals(result.symbol, "kotlin/text/uppercase().")
    assertEquals(result.locations.asScala.toList, Nil)
  }

  test("definition-jdk-symbol") {
    val result = pc.definition(at(mainPath, caret(main, "Builder()"))).get()
    assertEquals(result.symbol, "java/lang/StringBuilder#`<init>`().")
  }

  test("type-definition") {
    val result = pc.typeDefinition(at(mainPath, caret(main, "u)\n"))).get()
    assertEquals(result.symbol, "demo/User#")
    val List(location) = result.locations.asScala.toList
    assertEquals(location.getUri, modelPath.toUri.toString)
    assertEquals(location.getRange.getStart.getLine, 3)
  }

  test("type-definition-on-declaration") {
    val result = pc.typeDefinition(at(mainPath, caret(main, "u = User"))).get()
    assertEquals(result.symbol, "demo/User#")
  }

  // The classpath definition index finds a class file by the owner of a
  // symbol, so a library top-level function needs its JVM facade class.
  test("definition-library-facade-symbol") {
    val queried = List.newBuilder[String]
    val search = new SymbolSearch {
      def definition(symbol: String, source: URI): util.List[Location] = {
        queried += symbol
        util.Collections.emptyList()
      }
      def documentation(
          symbol: String,
          parents: ParentSymbols,
      ): Optional[SymbolDocumentation] =
        EmptySymbolSearch.documentation(symbol, parents)
      def definitionSourceToplevels(
          symbol: String,
          source: URI,
      ): util.List[String] =
        EmptySymbolSearch.definitionSourceToplevels(symbol, source)
      def search(
          query: String,
          target: String,
          visitor: SymbolSearchVisitor,
      ): Result =
        EmptySymbolSearch.search(query, target, visitor)
      def searchMethods(
          query: String,
          target: String,
          visitor: SymbolSearchVisitor,
      ): Result = EmptySymbolSearch.searchMethods(query, target, visitor)
    }
    val withSearch = pc.withSearch(search)
    try
      for (place <- List("case()", "Of(1, 2, 3)", "rintln("))
        withSearch.definition(at(mainPath, caret(main, place))).get()
    finally withSearch.shutdown()
    assertEquals(
      queried.result(),
      List(
        "kotlin/text/uppercase().", "kotlin/text/StringsKt#uppercase().",
        "kotlin/collections/listOf().",
        "kotlin/collections/CollectionsKt#listOf().", "kotlin/io/println().",
        "kotlin/io/ConsoleKt#println().",
      ),
    )
  }
}
