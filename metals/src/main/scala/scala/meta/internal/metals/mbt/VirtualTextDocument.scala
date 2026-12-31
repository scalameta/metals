package scala.meta.internal.metals.mbt

import java.net.URI
import java.util as ju
import javax.tools.JavaFileObject.Kind
import javax.tools.SimpleJavaFileObject

import scala.meta.internal.metals.MetalsEnrichments.*
import scala.meta.internal.mtags.Symbol
import scala.meta.internal.semanticdb as s
import scala.meta.pc
import scala.meta.pc.SemanticdbCompilationUnit

import org.eclipse.lsp4j as l

/**
 * This class is more or less the same as `Input.VirtualFile` but it has a parsed URI instead of a `path: String`.
 */
final case class VirtualTextDocument(
    private val _uri: URI,
    override val language: pc.Language,
    text: String,
    packages: Seq[String],
    _toplevelSymbols: collection.Seq[String],
    // For generated sources, the original definition of each line.
    origins: Map[Int, l.Range] = Map.empty,
    // The text that `origins` refer to, which might no longer be the current one.
    originText: String = "",
) extends SimpleJavaFileObject(_uri, Kind.SOURCE)
    with SemanticdbCompilationUnit {

  def pkg: String = packages.headOption.getOrElse("")
  override def packageSymbols(): ju.List[String] = packages.asJava
  override def uri(): URI = _uri
  override def toplevelSymbols(): ju.List[String] = _toplevelSymbols.asJava
  override def binaryName(): String = {
    // Convert SemanticDB symbol "java/io/File#" into a Java FQN "java.io.File"
    _toplevelSymbols.headOption match {
      case None =>
        pkg.replace('/', '.')
      case Some(sym) =>
        // Classes in the unnamed package have no prefix in Java.
        Symbol(sym.stripPrefix(Symbol.EmptyPackage.value)).toplevelClassName
    }
  }
  override def getName(): String = uri.toString
  override def getCharContent(ignoreEncodingErrors: Boolean): CharSequence =
    text
  def widen: SimpleJavaFileObject = this
}
object VirtualTextDocument {

  def fromDocument(
      language: pc.Language,
      pkgs: Seq[String],
      toplevelSymbols: collection.Seq[String],
      doc: s.TextDocument,
  ): VirtualTextDocument = {
    if (doc.uri.isEmpty) {
      throw new IllegalArgumentException("TextDocument.uri is empty")
    }
    // A file can exist but be empty
    // if (doc.text.isEmpty) {
    //   throw new IllegalArgumentException(
    //     "TextDocument.text is empty for uri: " + doc.uri
    //   )
    // }
    VirtualTextDocument(
      URI.create(doc.uri),
      language,
      doc.text,
      pkgs,
      toplevelSymbols,
    )
  }
}
