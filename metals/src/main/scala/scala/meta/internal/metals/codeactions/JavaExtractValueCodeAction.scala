package scala.meta.internal.metals.codeactions

import scala.concurrent.ExecutionContext
import scala.concurrent.Future

import scala.meta.internal.metals.Buffers
import scala.meta.internal.metals.Compilers
import scala.meta.internal.metals.MetalsEnrichments.*
import scala.meta.pc.CancelToken
import scala.meta.pc.CodeActionId

import org.eclipse.lsp4j as l

/**
 * Extracts the selected Java expression, or the expression at the cursor,
 * into a local variable declared before the enclosing statement.
 */
class JavaExtractValueCodeAction(
    compilers: Compilers,
    buffers: Buffers,
) extends CodeAction {

  override def kind: String = l.CodeActionKind.RefactorExtract
  override def isScala: Boolean = false
  override def isJava: Boolean = true
  override def maybeCodeActionId: Option[String] =
    Some(CodeActionId.ExtractValue)

  override def contribute(
      params: l.CodeActionParams,
      token: CancelToken,
  )(implicit ec: ExecutionContext): Future[Seq[l.CodeAction]] = {
    val path = params.getTextDocument().getUri().toAbsolutePath
    val range = params.getRange()
    // avoid compiling the file for lines that can't contain an expression
    val startLine = range.getStart().getLine()
    val endLine = range.getEnd().getLine()
    val hasCode = buffers
      .get(path)
      .exists(_.linesIterator.slice(startLine, endLine + 1).exists { line =>
        val trimmed = line.trim
        trimmed.nonEmpty && !trimmed.startsWith("//") &&
        !trimmed.startsWith("import ") && !trimmed.startsWith("package ")
      })
    if (!hasCode) Future.successful(Nil)
    else
      compilers
        .codeAction(
          new l.TextDocumentPositionParams(
            params.getTextDocument(),
            range.getStart(),
          ),
          token,
          CodeActionId.ExtractValue,
          Some(range),
        )
        .map { edits =>
          if (edits.isEmpty()) Nil
          else
            Seq(
              CodeActionBuilder.build(
                JavaExtractValueCodeAction.title,
                kind,
                changes = Seq(path -> edits.asScala.toSeq),
              )
            )
        }
  }
}

object JavaExtractValueCodeAction {
  val title = "Extract expression as local variable"
}
