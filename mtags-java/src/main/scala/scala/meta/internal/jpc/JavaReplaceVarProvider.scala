package scala.meta.internal.jpc

import javax.lang.model.`type`.ArrayType
import javax.lang.model.`type`.DeclaredType
import javax.lang.model.`type`.TypeKind
import javax.lang.model.`type`.TypeMirror
import javax.lang.model.`type`.WildcardType

import scala.jdk.CollectionConverters._

import scala.meta.pc.OffsetParams

import com.sun.source.tree.LambdaExpressionTree
import com.sun.source.tree.VariableTree
import com.sun.source.util.TreePath
import com.sun.source.util.Trees
import org.eclipse.{lsp4j => l}

/**
 * Replaces `var` in a local variable declaration with the inferred type, e.g.
 * `var list = List.of("a")` becomes `List<String> list = List.of("a")`.
 * Adds imports when needed. Types that can't be written in source (anonymous,
 * intersection or captured types) are not offered.
 */
final class JavaReplaceVarProvider(
    compiler: JavaMetalsCompiler,
    params: OffsetParams
) {

  def textEdits(): List[l.TextEdit] = {
    params.checkCanceled()
    compiler
      .nodeAtPosition(params)
      .flatMap { case (compilation, cursorPath) =>
        for {
          path <- enclosingVariable(cursorPath)
          edits <- edits(compilation, path)
        } yield edits
      }
      .getOrElse(Nil)
  }

  private def edits(
      compilation: JavaSourceCompile,
      path: TreePath
  ): Option[List[l.TextEdit]] = {
    val cu = compilation.cu
    val trees = Trees.instance(compilation.task)
    val positions = trees.getSourcePositions
    val text = params.text()
    val variable = path.getLeaf.asInstanceOf[VariableTree]
    val name = variable.getName.toString
    val start = positions.getStartPosition(cu, variable).toInt
    val end = positions.getEndPosition(cu, variable).toInt
    for {
      nameOffset <- Positions.findNameOffset(text, start, end, name)
      varOffset <- varKeywordOffset(text, start, nameOffset)
      element <- Option(trees.getElement(path))
      tpe = element.asType()
      if isWritable(tpe.getKind)
      if isDenotable(tpe)
      shortener = JavaTypeShortener.forPath(
        cu,
        path,
        compilation.task.getElements
      )
      rendered = shortener.shorten(tpe)
      if isWritable(rendered)
    } yield {
      val range = Positions.toLspRange(
        cu.getLineMap,
        varOffset,
        varOffset + 3,
        text
      )
      JavaAutoImportEditor
        .imports(text, shortener.newImports)
        .toList :+ new l.TextEdit(range, rendered)
    }
  }

  // `var` used as the type of a local variable, possibly after modifiers
  private def varKeywordOffset(
      text: String,
      start: Int,
      nameOffset: Int
  ): Option[Int] =
    Option
      .when(start >= 0 && start <= nameOffset) {
        val beforeName = text.substring(start, nameOffset)
        val trimmed = beforeName.stripTrailing()
        Option.when(
          trimmed.endsWith("var") && (trimmed.length == 3 ||
            !Character.isJavaIdentifierPart(trimmed.charAt(trimmed.length - 4)))
        )(start + trimmed.length - 3)
      }
      .flatten

  private def enclosingVariable(path: TreePath): Option[TreePath] =
    if (path == null) None
    else
      path.getLeaf match {
        // stop here, the enclosing declaration is not what was asked about
        case _: VariableTree =>
          Option.when(
            !path.getParentPath.getLeaf.isInstanceOf[LambdaExpressionTree]
          )(path)
        case _ => enclosingVariable(path.getParentPath)
      }

  private def isWritable(kind: TypeKind): Boolean =
    kind match {
      case TypeKind.ERROR | TypeKind.INTERSECTION | TypeKind.NONE |
          TypeKind.NULL | TypeKind.VOID =>
        false
      case _ => true
    }

  // anonymous types are rendered as an empty string, leaving `List<>` behind
  private def isDenotable(tpe: TypeMirror): Boolean =
    tpe match {
      case declared: DeclaredType =>
        declared.asElement.getSimpleName.length > 0 &&
        declared.getTypeArguments.asScala.forall(isDenotable)
      case array: ArrayType => isDenotable(array.getComponentType)
      case wildcard: WildcardType =>
        Option(wildcard.getExtendsBound).forall(isDenotable) &&
        Option(wildcard.getSuperBound).forall(isDenotable)
      case _ => true
    }

  private def isWritable(tpe: String): Boolean =
    tpe.nonEmpty &&
      !tpe.contains("#") &&
      !tpe.contains("anonymous") &&
      !tpe.contains("captured wildcard") &&
      !tpe.contains("<any>")
}
