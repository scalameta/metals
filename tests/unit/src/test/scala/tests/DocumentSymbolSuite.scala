package tests

import scala.meta.internal.metals.BuildInfo as V
import scala.meta.internal.metals.MetalsEnrichments.*
import scala.meta.internal.mtags.Mtags
import scala.meta.internal.mtags.Semanticdbs
import scala.meta.internal.parsing.DocumentSymbolProvider
import scala.meta.internal.semanticdb as s

import tests.MetalsTestEnrichments.*

/**
 * Checks the positions of document symbols inside a document
 */
abstract class DocumentSymbolSuite(
    directoryName: String,
    inputProperties: => InputProperties,
    scalaVersion: String,
) extends DirectoryExpectSuite(directoryName) {

  override lazy val input: InputProperties = inputProperties

  override def testCases(): List[ExpectTestCase] = {
    for {
      file <- input.allFiles
      if file.isScalaOrJava
    } yield {
      ExpectTestCase(
        file,
        () => {
          val (buffers, trees) = TreeUtils.getTrees(scalaVersion)
          val documentSymbolProvider = new DocumentSymbolProvider(
            trees = trees,
            mtags = () => Mtags.testingSingleton,
            buffers = buffers,
            supportsHierarchicalDocumentSymbols = true,
          )

          // populate buffers
          buffers.put(file.file, file.code)

          val documentSymbols = documentSymbolProvider
            .documentSymbols(file.file)
            .swap
            .toOption
            .get
            .asScala

          val flatSymbols =
            documentSymbols.toSeq.toSymbolInformation(file.file.toURI.toString)
          val textDocument = s.TextDocument(
            schema = s.Schema.SEMANTICDB4,
            language = s.Language.SCALA,
            text = file.input.text,
            occurrences = flatSymbols.map(_.toSymbolOccurrence),
          )

          Semanticdbs.printTextDocument(textDocument)
        },
      )
    }
  }

}

class DocumentSymbolScala2Suite
    extends DocumentSymbolSuite(
      "documentSymbol",
      InputProperties.scala2(),
      V.scala213,
    )

@munit.IgnoreSuite
class DocumentSymbolScala3Suite
    extends DocumentSymbolSuite(
      "documentSymbol-scala3",
      InputProperties.scala3(),
      V.scala3,
    )
