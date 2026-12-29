package scala.meta.internal.metals.codeactions

import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.util.control.NonFatal

import scala.meta.internal.metals.Buffers
import scala.meta.internal.metals.MetalsEnrichments.*
import scala.meta.internal.parsing.JavaTopLevelType
import scala.meta.internal.parsing.JavaTrees
import scala.meta.pc.CancelToken

import com.google.googlejavaformat.java.ImportOrderer
import com.google.googlejavaformat.java.JavaFormatterOptions.Style
import com.google.googlejavaformat.java.RemoveUnusedImports
import org.eclipse.lsp4j as l
import org.eclipse.lsp4j.jsonrpc.messages.Either as JEither

/**
 * Moves a top-level Java type into its own file next to the current one, with
 * the package declaration and the imports it needs.
 */
class JavaExtractTypeToFile(javaTrees: JavaTrees, buffers: Buffers)
    extends CodeAction {
  import JavaExtractTypeToFile.*

  override def kind: String = l.CodeActionKind.RefactorExtract
  override def isScala: Boolean = false
  override def isJava: Boolean = true

  override def contribute(
      params: l.CodeActionParams,
      token: CancelToken,
  )(implicit ec: ExecutionContext): Future[Seq[l.CodeAction]] = Future {
    val path = params.getTextDocument().getUri().toAbsolutePath
    val range = params.getRange()
    for {
      text <- buffers.get(path).orElse(path.readTextOpt).toSeq
      // the edits are based on offsets, so the tree has to match this text
      cu <- javaTrees.parseSnapshot(path, text).toSeq
      types = javaTrees.topLevelTypes(cu, text)
      if types.length > 1 && !javaTrees.hasSealedWithoutPermits(cu)
      tpe <- types
      if tpe.name != path.filename.stripSuffix(".java")
      target = path.parent.resolve(s"${tpe.name}.java")
      if !target.exists
      if isOnDeclarationName(text, tpe, range)
      start = startWithJavadoc(text, tpe)
      newContent = newFileContent(
        Option(cu.getPackageName()).map(_.toString()),
        cu.getImports().asScala.map(_.toString().trim).toList,
        text.substring(start, tpe.endOffset),
      )
      input = scala.meta.inputs.Input.VirtualFile(path.toURI.toString, text)
      (removeStart, removeEnd) = removalRange(text, start, tpe.endOffset)
      removal = new l.TextEdit(
        scala.meta.inputs.Position.Range(input, removeStart, removeEnd).toLsp,
        "",
      )
      targetUri = target.toURI.toString
    } yield CodeActionBuilder.build(
      title(tpe.name),
      kind,
      documentChanges = List(
        Right(new l.CreateFile(targetUri)),
        Left(
          new l.TextDocumentEdit(
            new l.VersionedTextDocumentIdentifier(targetUri, null),
            java.util.List.of(
              edit(
                new l.TextEdit(
                  new l.Range(new l.Position(0, 0), new l.Position(0, 0)),
                  newContent,
                )
              )
            ),
          )
        ),
        Left(
          new l.TextDocumentEdit(
            new l.VersionedTextDocumentIdentifier(path.toURI.toString, null),
            java.util.List.of(edit(removal)),
          )
        ),
      ),
    )
  }
}

object JavaExtractTypeToFile {
  private def edit(textEdit: l.TextEdit) =
    JEither.forLeft[l.TextEdit, l.SnippetTextEdit](textEdit)

  def title(name: String): String = s"Extract `$name` to a separate file"

  /** The cursor has to be on the type keyword and name, e.g. `class Foo`. */
  private def isOnDeclarationName(
      text: String,
      tpe: JavaTopLevelType,
      range: l.Range,
  ): Boolean =
    scala.meta.inputs.Position
      .Range(
        scala.meta.inputs.Input.String(text),
        tpe.headerStart,
        tpe.nameEnd,
      )
      .toLsp
      .overlapsWith(range)

  /** Includes a Javadoc right above the declaration. */
  private def startWithJavadoc(text: String, tpe: JavaTopLevelType): Int = {
    val start = tpe.startOffset
    val before = text.substring(0, start).stripTrailing()
    if (before.endsWith("*/")) {
      // comments don't nest, so the one ending here starts at the first `/*`
      // after the previous comment end. Searching after the previous
      // declaration keeps string literals out.
      val previousComment = before.lastIndexOf("*/", before.length - 3)
      val from =
        if (previousComment < 0) tpe.previousEnd
        else math.max(tpe.previousEnd, previousComment + 2)
      val open = before.indexOf("/*", from)
      if (open >= 0 && before.startsWith("/**", open)) open else start
    } else start
  }

  /**
   * Removes whole lines, collapsing the blank lines left around the type. If
   * other code shares a line with the type, only the type is removed.
   */
  private def removalRange(
      text: String,
      start: Int,
      end: Int,
  ): (start: Int, end: Int) = {
    val lineStart = text.lastIndexOf('\n', start - 1) + 1
    val lineEnd = text.indexOf('\n', end) match {
      case -1 => text.length
      case i => i
    }
    val ownsLines = text.substring(lineStart, start).isBlank &&
      text.substring(end, lineEnd).isBlank
    if (!ownsLines) {
      val spaces = text
        .substring(0, start)
        .reverseIterator
        .takeWhile(c => c == ' ' || c == '\t')
        .length
      (start - spaces, end)
    } else {
      var e = math.min(lineEnd + 1, text.length)
      val blankBefore =
        lineStart == 0 || text.substring(0, lineStart).endsWith("\n\n")
      if (blankBefore) {
        while (e < text.length && text.charAt(e) == '\n') e += 1
      }
      (lineStart, e)
    }
  }

  private def newFileContent(
      pkg: Option[String],
      imports: List[String],
      tpe: String,
  ): String = {
    val header = pkg.map(p => s"package $p;\n\n").getOrElse("")
    val allImports =
      imports.mkString("", "\n", if (imports.isEmpty) "" else "\n\n")
    val raw = s"$header$allImports$tpe\n"
    try
      ImportOrderer.reorderImports(
        RemoveUnusedImports.removeUnusedImports(raw),
        Style.GOOGLE,
      )
    catch {
      case NonFatal(_) => raw
    }
  }
}
