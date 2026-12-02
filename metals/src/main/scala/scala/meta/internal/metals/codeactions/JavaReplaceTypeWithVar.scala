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
 * Replaces the explicit type of a Java local variable with `var`.
 */
class JavaReplaceTypeWithVar(
    compilers: Compilers,
    buffers: Buffers,
) extends CodeAction {

  override def kind: String = l.CodeActionKind.RefactorRewrite
  override def isScala: Boolean = false
  override def isJava: Boolean = true
  override def maybeCodeActionId: Option[String] =
    Some(CodeActionId.ReplaceTypeWithVar)

  override def contribute(
      params: l.CodeActionParams,
      token: CancelToken,
  )(implicit ec: ExecutionContext): Future[Seq[l.CodeAction]] = {
    val path = params.getTextDocument().getUri().toAbsolutePath
    val range = params.getRange()
    val position = range.getStart()
    // avoid compiling the file unless the line looks like an initialized declaration
    val maybeDeclaration = buffers
      .get(path)
      .flatMap(_.linesIterator.drop(position.getLine()).nextOption())
      .flatMap(JavaReplaceTypeWithVar.Declaration.findFirstMatchIn(_))
      .exists { declaration =>
        // a selection beyond the declared type and name is not a request to change the type
        val end = range.getEnd()
        range.getStart() == end ||
        (end.getLine() == position.getLine() &&
          end.getCharacter() <= declaration.end - 1)
      }
    if (!maybeDeclaration) Future.successful(Nil)
    else
      compilers
        .codeAction(
          new l.TextDocumentPositionParams(params.getTextDocument(), position),
          token,
          CodeActionId.ReplaceTypeWithVar,
          None,
        )
        .map { edits =>
          if (edits.isEmpty()) Nil
          else
            Seq(
              CodeActionBuilder.build(
                JavaReplaceTypeWithVar.title,
                kind,
                changes = Seq(path -> edits.asScala.toSeq),
              )
            )
        }
  }
}

object JavaReplaceTypeWithVar {
  val title = "Replace explicit type with `var`"
  private val Declaration = """[\w$>\]]\s+[\w$]+\s*=(?!=)""".r
}
