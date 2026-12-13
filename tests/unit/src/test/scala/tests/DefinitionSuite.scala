package tests

import scala.meta.*
import scala.meta.internal.inputs.*
import scala.meta.internal.metals.JdkSources
import scala.meta.internal.metals.MetalsEnrichments.*
import scala.meta.internal.metals.ScalaVersions
import scala.meta.internal.mtags.OnDemandSymbolIndex
import scala.meta.internal.mtags.Semanticdbs
import scala.meta.internal.mtags.Symbol
import scala.meta.internal.semanticdb as s
import scala.meta.internal.semanticdb.Implicits.*
import scala.meta.internal.semanticdb.Scala.*

/**
 * Assert that every identifier has a definition and every non-identifier has no definition.
 *
 * This test suite runs the full indexing pipeline:
 * - Project source files
 * - Project SemanticDB files
 * - Dependency sources
 * We then run through all Scala files in the input project and query the index at the position of
 * every token, including whitespace, delimiters and comment tokens.
 *
 * To keep the tests readable, we only include the filename of the definition position and leave it
 * to separate test suites to assert that the range positions are accurate.
 */

abstract class DefinitionSuiteBase(
    inputProps: () => InputProperties,
    directory: String,
    dialect: Dialect,
    badFileNames: List[String] = List.empty,
) extends DirectoryExpectSuite(directory) {

  override lazy val input: InputProperties = inputProps()

  private def loadIndex(): OnDemandSymbolIndex = {
    val index = OnDemandSymbolIndex.empty()
    // Step 1. Index project sources
    input.allFiles.foreach { source =>
      index.addSourceFile(source.file, Some(source.sourceDirectory), dialect)
    }
    // Step 2. Index dependency sources
    index.addSourceJar(JdkSources().toOption.get, dialect)
    input.dependencySources.entries.foreach { jar =>
      val scalaVersion = ScalaVersions
        .scalaBinaryVersionFromJarName(jar.filename)
        .getOrElse("2.13")
      index.addSourceJar(
        jar,
        ScalaVersions.dialectForScalaVersion(
          scalaVersion,
          includeSource3 = true,
        ),
      )
    }
    index
  }

  override def testCases(): List[ExpectTestCase] = {
    lazy val index = loadIndex()
    def hasKnownIssues(file: InputFile): Boolean = {
      badFileNames.exists { filename => file.file.toNIO.endsWith(filename) }
    }
    input.scalaFiles.map { file =>
      ExpectTestCase(
        file,
        { () =>
          val input = file.input
          val tokens = dialect(input).tokenize.get
          val sb = new StringBuilder
          tokens.foreach(token => {
            sb.append(token.syntax)
            val semanticdbPath = classpath.getSemanticdbPath(file.file)
            val textDocument = classpath.textDocument(file.file).get
            def localDefinition(symbol: Symbol): Option[s.Range] = {
              textDocument.occurrences.collectFirst {
                case occ
                    if occ.symbol == symbol.value && occ.role.isDefinition =>
                  occ.range.get
              }
            }
            def symbol(path: AbsolutePath, range: s.Range): Option[Symbol] = {
              for {
                document <- Semanticdbs.loadTextDocuments(path).documents
                occ <- document.occurrences.find { occ =>
                  // zero ranges will not be used by definition
                  def nonZeroRanges = occ.range.exists(r =>
                    r.startCharacter != r.endCharacter
                  ) && range.startCharacter != range.endCharacter
                  nonZeroRanges && (
                    occ.range.exists(range.encloses) ||
                      occ.range.exists(_.encloses(range))
                  )
                }
              } yield Symbol(occ.symbol)
            }.headOption
            val obtained = symbol(semanticdbPath, token.pos.toRange)
            def filename(path: AbsolutePath): String = {
              val name = path.toNIO.getFileName.toString
              if (name.endsWith(".semanticdb")) name.replace(".scala", "")
              else name
            }
            token match {
              case _: Token.Ident | _: Token.Interpolation.Id =>
                obtained match {
                  case Some(symbol) =>
                    if (symbol.isLocal) {
                      localDefinition(symbol) match {
                        case Some(_) =>
                          Semanticdbs.printSymbol(sb, filename(semanticdbPath))
                        case None =>
                          Semanticdbs.printSymbol(sb, "no local definition")
                      }
                    } else {
                      val definition = index.definition(symbol) match {
                        case Some(defn) =>
                          val fallback =
                            if (defn.querySymbol == defn.definitionSymbol) ""
                            else if (
                              defn.querySymbol.value.stripSuffix(".") ==
                                defn.definitionSymbol.value.stripSuffix("#")
                            ) {
                              // Ignore fallback from companion object to class.
                              ""
                            } else {
                              s" fallback to ${defn.definitionSymbol}"
                            }
                          filename(defn.path) + fallback
                        case None =>
                          if (shouldHaveDefinition(symbol.value)) {
                            if (!hasKnownIssues(file)) {
                              scribe.error(
                                token.pos
                                  .formatMessage(
                                    "error",
                                    s"missing definition for $symbol",
                                  )
                                  .stripLineEnd
                              )
                            }
                            "<no file>"
                          } else {
                            ""
                          }
                      }
                      if (!symbol.isPackage && !definition.isEmpty) {
                        Semanticdbs.printSymbol(sb, definition)
                      }
                    }
                  case None =>
                    sb.append("/*<no symbol>*/")
                }
              case _ =>
                obtained match {
                  case Some(symbol) =>
                    Semanticdbs.printSymbol(sb, "unexpected: " + symbol)
                  case None => ()
                }
            }
          })
          val obtained = sb.toString()
          obtained
        },
      )
    }
  }

  private val symbolsWithoutDefition: List[String] =
    //format: off
    List(
      "scala/Any#",
      "scala/Nothing#",
      "scala/Null#",
      "scala/Singleton#",
      "scala/AnyRef#",
      "java/lang/Object#",
      "scala/`|`#",
      "scala/`&`#"
    )
    //format: on

  def shouldHaveDefinition(symbol: String): Boolean =
    !symbol.isPackage && !symbolsWithoutDefition.exists(v =>
      symbol.startsWith(v)
    )
}

class DefinitionScala2Suite
    extends DefinitionSuiteBase(
      inputProps = () => InputProperties.scala2(),
      directory = "definition",
      dialect = dialects.Scala213,
      badFileNames = List(
        "ForComprehensions.scala" // local symbols in large for comprehensions cause problems
      ),
    )

// NOTE(olafurpg):This mostly passes but relies on definitions from a few scala3
// libraries that we now treat as "binaryVersion=2.13" because we disabled Scala
// 3 support in the cross-matrix.
@munit.IgnoreSuite
class DefinitionScala3Suite
    extends DefinitionSuiteBase(
      inputProps = () => InputProperties.scala3(),
      directory = "definition-scala3",
      dialect = dialects.Scala3,
      badFileNames = List(
        "Extension.scala"
      ),
    )
