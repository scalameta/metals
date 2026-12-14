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
 * Replaces `var` in a Java local variable declaration with its inferred type.
 */
class JavaReplaceVarWithType(
    compilers: Compilers,
    buffers: Buffers,
) extends CodeAction {

  override def kind: String = l.CodeActionKind.RefactorRewrite
  override def isScala: Boolean = false
  override def isJava: Boolean = true
  override def maybeCodeActionId: Option[String] =
    Some(CodeActionId.InsertInferredType)

  override def contribute(
      params: l.CodeActionParams,
      token: CancelToken,
  )(implicit ec: ExecutionContext): Future[Seq[l.CodeAction]] = {
    val path = params.getTextDocument().getUri().toAbsolutePath
    val position = params.getRange().getStart()
    // avoid compiling the file unless the line declares a `var`
    val declaresVar = buffers
      .get(path)
      .flatMap(_.linesIterator.drop(position.getLine()).nextOption())
      .exists(line =>
        JavaReplaceVarWithType.VarDeclaration.findFirstIn(line).isDefined
      )
    if (!declaresVar) Future.successful(Nil)
    else
      compilers
        .codeAction(
          new l.TextDocumentPositionParams(params.getTextDocument(), position),
          token,
          CodeActionId.InsertInferredType,
          None,
        )
        .map { edits =>
          if (edits.isEmpty()) Nil
          else
            Seq(
              CodeActionBuilder.build(
                JavaReplaceVarWithType.title,
                kind,
                changes = Seq(path -> edits.asScala.toSeq),
              )
            )
        }
  }
}

object JavaReplaceVarWithType {
  val title = "Replace `var` with explicit type"
  private val VarDeclaration = """(^|[^\w$])var\s+[\w$]+\s*[=:]""".r
}
