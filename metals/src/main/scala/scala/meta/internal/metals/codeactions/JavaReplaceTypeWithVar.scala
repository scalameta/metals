package scala.meta.internal.metals.codeactions

import scala.concurrent.ExecutionContext
import scala.concurrent.Future

import scala.meta.internal.metals.Compilers
import scala.meta.internal.metals.MetalsEnrichments.*
import scala.meta.internal.parsing.JavaTrees
import scala.meta.pc.CancelToken
import scala.meta.pc.CodeActionId

import org.eclipse.lsp4j as l

/**
 * Replaces the explicit type of a Java local variable with `var`.
 */
class JavaReplaceTypeWithVar(
    compilers: Compilers,
    javaTrees: JavaTrees,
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
    // avoid compiling the file unless the cursor is in an initialized declaration
    Future(
      javaTrees
        .findEnclosingJavaVariable(path, position, onNameOnly = false)
        .exists { variable =>
          // a selection beyond the declared type and name is not a request to change the type
          val end = range.getEnd()
          val nameEnd = variable.nameRange.getEnd()
          variable.typ != "var" && variable.hasInitializer &&
          (position == end ||
            (end.getLine() == nameEnd.getLine() &&
              end.getCharacter() <= nameEnd.getCharacter()))
        }
    ).flatMap {
      case false => Future.successful(Nil)
      case true =>
        compilers
          .codeAction(
            new l.TextDocumentPositionParams(
              params.getTextDocument(),
              position,
            ),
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
}

object JavaReplaceTypeWithVar {
  val title = "Replace explicit type with `var`"
}
