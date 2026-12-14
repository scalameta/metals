package scala.meta.internal.jpc

import java.lang.annotation.ElementType
import java.lang.annotation.Target
import javax.lang.model.`type`.TypeKind
import javax.lang.model.element.ElementKind
import javax.lang.model.element.ExecutableElement

import scala.jdk.CollectionConverters._

import scala.meta.pc.OffsetParams

import com.sun.source.tree.BlockTree
import com.sun.source.tree.ExpressionTree
import com.sun.source.tree.ForLoopTree
import com.sun.source.tree.LiteralTree
import com.sun.source.tree.MethodInvocationTree
import com.sun.source.tree.NewArrayTree
import com.sun.source.tree.NewClassTree
import com.sun.source.tree.ParameterizedTypeTree
import com.sun.source.tree.ParenthesizedTree
import com.sun.source.tree.Tree
import com.sun.source.tree.TypeCastTree
import com.sun.source.tree.VariableTree
import com.sun.source.util.TreePath
import com.sun.source.util.Trees
import com.sun.tools.javac.api.BasicJavacTask
import com.sun.tools.javac.code.Source
import org.eclipse.{lsp4j => l}

/**
 * Replaces the explicit type of a local variable with `var`, e.g.
 * `String name = "a"` becomes `var name = "a"`.
 *
 * Only offered when `var` infers exactly the declared type, so the initializer
 * has to be a standalone expression: poly expressions (diamond, generic method
 * calls without explicit type arguments, conditionals, lambdas, ...) take
 * their type from the declaration and would change meaning.
 */
final class JavaReplaceTypeWithVarProvider(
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
          edit <- edit(compilation, path)
        } yield List(edit)
      }
      .getOrElse(Nil)
  }

  private def edit(
      compilation: JavaSourceCompile,
      path: TreePath
  ): Option[l.TextEdit] = {
    val cu = compilation.cu
    val trees = Trees.instance(compilation.task)
    val types = compilation.task.getTypes
    val positions = trees.getSourcePositions
    val text = params.text()
    val variable = path.getLeaf.asInstanceOf[VariableTree]
    val typeTree = variable.getType
    val typeStart = positions.getStartPosition(cu, typeTree).toInt
    val typeEnd = positions.getEndPosition(cu, typeTree).toInt
    val varEnd = positions.getEndPosition(cu, variable).toInt
    val name = variable.getName.toString
    for {
      init <- Option(variable.getInitializer)
      if supportsVar(compilation)
      if typeStart >= 0 && typeEnd > typeStart && varEnd <= text.length
      if text.substring(typeStart, typeEnd) != "var"
      // annotations inside the type would be lost
      if !text.substring(typeStart, typeEnd).contains("@")
      if !hasTypeOnlyAnnotation(path, trees)
      if isLocal(trees.getElement(path))
      if isSingleDeclarator(path)
      nameOffset <- Positions.findNameOffset(text, typeEnd, varEnd, name)
      // rejects C-style arrays (`int a[] = ...`) and multiple declarators
      if text.substring(typeEnd, nameOffset).isBlank
      if text.substring(nameOffset + name.length).stripLeading.startsWith("=")
      initPath = new TreePath(path, init)
      if isStandalone(init, initPath, trees)
      declared = trees.getTypeMirror(path)
      initType = trees.getTypeMirror(initPath)
      if declared != null && initType != null
      if initType.getKind != TypeKind.NULL && initType.getKind != TypeKind.ERROR
      if types.isSameType(declared, initType)
    } yield {
      val range = Positions.toLspRange(cu.getLineMap, typeStart, typeEnd, text)
      new l.TextEdit(range, "var")
    }
  }

  private def supportsVar(compilation: JavaSourceCompile): Boolean = {
    val context = compilation.task.asInstanceOf[BasicJavacTask].getContext
    Source.instance(context).compareTo(Source.JDK10) >= 0
  }

  // a `TYPE_USE` only annotation applies to the type, which `var` can't carry
  private def hasTypeOnlyAnnotation(path: TreePath, trees: Trees): Boolean = {
    val modifiers = path.getLeaf.asInstanceOf[VariableTree].getModifiers
    val modifiersPath = new TreePath(path, modifiers)
    modifiers.getAnnotations.asScala.exists { annotation =>
      val annotationPath = new TreePath(modifiersPath, annotation)
      val typePath =
        new TreePath(annotationPath, annotation.getAnnotationType)
      Option(trees.getElement(typePath))
        .flatMap(element => Option(element.getAnnotation(classOf[Target])))
        .exists { target =>
          val kinds = target.value.toList
          kinds.contains(ElementType.TYPE_USE) &&
          !kinds.contains(ElementType.LOCAL_VARIABLE)
        }
    }
  }

  private def isLocal(element: javax.lang.model.element.Element): Boolean =
    element != null && (element.getKind == ElementKind.LOCAL_VARIABLE ||
      element.getKind == ElementKind.RESOURCE_VARIABLE)

  // `var` is not allowed in compound declarations like `int a = 1, b = 2;`
  private def isSingleDeclarator(path: TreePath): Boolean = {
    val variable = path.getLeaf
    val typeTree = path.getLeaf.asInstanceOf[VariableTree].getType
    val siblings: List[Tree] = path.getParentPath.getLeaf match {
      case block: BlockTree =>
        block.getStatements.toArray.toList.collect { case t: Tree =>
          t
        }
      case loop: ForLoopTree =>
        loop.getInitializer.toArray.toList.collect { case t: Tree =>
          t
        }
      case _ => Nil
    }
    !siblings.exists {
      case other: VariableTree =>
        (other ne variable) && (other.getType eq typeTree)
      case _ => false
    }
  }

  private def isStandalone(
      expr: ExpressionTree,
      path: TreePath,
      trees: Trees
  ): Boolean =
    expr match {
      case paren: ParenthesizedTree =>
        isStandalone(
          paren.getExpression,
          new TreePath(path, paren.getExpression),
          trees
        )
      case _: LiteralTree => true
      case _: TypeCastTree => true
      case newArray: NewArrayTree => newArray.getType != null
      case newClass: NewClassTree =>
        newClass.getClassBody == null && !isDiamond(newClass)
      case call: MethodInvocationTree =>
        trees.getElement(path) match {
          case method: ExecutableElement =>
            method.getTypeParameters.isEmpty || !call.getTypeArguments.isEmpty
          case _ => false
        }
      case _ =>
        expr.getKind match {
          case Tree.Kind.IDENTIFIER | Tree.Kind.MEMBER_SELECT |
              Tree.Kind.ARRAY_ACCESS =>
            true
          case kind =>
            // arithmetic, comparison, logical, unary and assignment operators
            classOf[com.sun.source.tree.BinaryTree].isAssignableFrom(
              kind.asInterface
            ) || classOf[com.sun.source.tree.UnaryTree].isAssignableFrom(
              kind.asInterface
            )
        }
    }

  private def isDiamond(newClass: NewClassTree): Boolean =
    newClass.getIdentifier match {
      case tpe: ParameterizedTypeTree => tpe.getTypeArguments.isEmpty
      case _ => false
    }

  private def enclosingVariable(path: TreePath): Option[TreePath] =
    if (path == null) None
    else
      path.getLeaf match {
        case _: VariableTree => Some(path)
        case _: BlockTree => None
        case _ => enclosingVariable(path.getParentPath)
      }
}
