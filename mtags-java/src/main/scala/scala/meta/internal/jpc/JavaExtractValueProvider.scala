package scala.meta.internal.jpc

import javax.lang.model.`type`.TypeKind
import javax.lang.model.`type`.TypeMirror
import javax.lang.model.element.PackageElement
import javax.lang.model.element.TypeElement

import scala.annotation.tailrec
import scala.collection.mutable

import scala.meta.pc.OffsetParams

import com.sun.source.tree.ArrayAccessTree
import com.sun.source.tree.AssignmentTree
import com.sun.source.tree.BinaryTree
import com.sun.source.tree.BlockTree
import com.sun.source.tree.CaseTree
import com.sun.source.tree.ClassTree
import com.sun.source.tree.CompoundAssignmentTree
import com.sun.source.tree.ConditionalExpressionTree
import com.sun.source.tree.EnhancedForLoopTree
import com.sun.source.tree.ExpressionStatementTree
import com.sun.source.tree.ExpressionTree
import com.sun.source.tree.IdentifierTree
import com.sun.source.tree.InstanceOfTree
import com.sun.source.tree.LambdaExpressionTree
import com.sun.source.tree.LiteralTree
import com.sun.source.tree.MemberSelectTree
import com.sun.source.tree.MethodInvocationTree
import com.sun.source.tree.MethodTree
import com.sun.source.tree.NewClassTree
import com.sun.source.tree.ParenthesizedTree
import com.sun.source.tree.StatementTree
import com.sun.source.tree.SwitchExpressionTree
import com.sun.source.tree.Tree
import com.sun.source.tree.TypeCastTree
import com.sun.source.tree.UnaryTree
import com.sun.source.tree.VariableTree
import com.sun.source.util.TreePath
import com.sun.source.util.TreePathScanner
import com.sun.source.util.TreeScanner
import com.sun.source.util.Trees
import org.eclipse.{lsp4j => l}

/**
 * Extracts an expression into a local variable declared right before the
 * enclosing statement, e.g. `foo(bar(1))` becomes
 * `Bar bar = bar(1);` followed by `foo(bar)`.
 *
 * The expression is the selection, or the expression at the cursor when the
 * selection is empty. The action is only offered when moving the expression
 * before the statement keeps evaluation order and conditional evaluation:
 * not in the right operand of `&&`/`||`, branches of `?:`, loop conditions,
 * lambda bodies, field initializers, or after an expression with side effects.
 */
final class JavaExtractValueProvider(
    compiler: JavaMetalsCompiler,
    params: OffsetParams,
    selection: Option[l.Range]
) {

  def textEdits(): List[l.TextEdit] = {
    params.checkCanceled()
    val compilation = compiler.compilationTask(params).withAnalyzePhase()
    params.checkCanceled()
    new Extraction(compilation).edits().getOrElse(Nil)
  }

  private final class Extraction(compilation: JavaSourceCompile) {
    private val cu = compilation.cu
    private val trees = Trees.instance(compilation.task)
    private val positions = trees.getSourcePositions
    private val text = params.text()

    private def startOf(tree: Tree): Int =
      positions.getStartPosition(cu, tree).toInt
    private def endOf(tree: Tree): Int =
      positions.getEndPosition(cu, tree).toInt

    def edits(): Option[List[l.TextEdit]] =
      for {
        exprPath <- selectedExpression()
        statementPath <- enclosingStatement(exprPath)
        exprType <- Option(trees.getTypeMirror(exprPath))
        if isValueType(exprType.getKind)
        tpe = primitiveTarget(exprPath, exprType).getOrElse(exprType)
        shortener = JavaTypeShortener.forPath(
          cu,
          exprPath,
          compilation.task.getElements
        )
        rendered = shortener.shorten(tpe)
        if isWritable(rendered)
      } yield {
        val expr = exprPath.getLeaf
        val exprStart = startOf(expr)
        val exprEnd = endOf(expr)
        val statementStart = startOf(statementPath.getLeaf)
        val name = uniqueName(baseName(expr), usedNames(statementPath))
        val declaration =
          s"$rendered $name = ${text.substring(exprStart, exprEnd)};"
        val newText = declaration + "\n" + indentation(statementStart) +
          text.substring(statementStart, exprStart) + name
        val edit = new l.TextEdit(
          Positions.toLspRange(cu.getLineMap, statementStart, exprEnd, text),
          newText
        )
        JavaAutoImportEditor
          .imports(text, shortener.newImports)
          .toList :+ edit
      }

    /**
     * A constant like `1` may be narrowed when assigned or returned, e.g.
     * `byte b = 1`, so the new variable has to use the target type.
     */
    private def primitiveTarget(
        exprPath: TreePath,
        exprType: TypeMirror
    ): Option[TypeMirror] = {
      val expr = exprPath.getLeaf
      val parentPath = exprPath.getParentPath
      val target = parentPath.getLeaf match {
        case variable: VariableTree if variable.getInitializer eq expr =>
          Option(trees.getTypeMirror(parentPath))
        case assign: AssignmentTree if assign.getExpression eq expr =>
          Option(trees.getTypeMirror(parentPath))
        case _ if parentPath.getLeaf.getKind == Tree.Kind.RETURN =>
          ancestors(parentPath)
            .map(_.getLeaf)
            .collectFirst {
              case method: MethodTree => Some(method)
              case _: LambdaExpressionTree => None
            }
            .flatten
            .flatMap(method => Option(method.getReturnType))
            .flatMap(returnType =>
              Option(trees.getTypeMirror(new TreePath(parentPath, returnType)))
            )
        case _ => None
      }
      target.filter(t =>
        t.getKind.isPrimitive && exprType.getKind.isPrimitive &&
          t.getKind != exprType.getKind
      )
    }

    private def selectedExpression(): Option[TreePath] =
      selection.flatMap(offsets) match {
        case Some((start, end)) =>
          enclosingExpressions(start, end).find(p =>
            startOf(p.getLeaf) == start && endOf(p.getLeaf) == end
          )
        case None =>
          val offset = params.offset()
          enclosingExpressions(offset, offset).find(isExtractableAtCursor)
      }

    /** Expressions enclosing the range, innermost first. */
    private def enclosingExpressions(start: Int, end: Int): List[TreePath] = {
      var result = List.empty[TreePath]
      val scanner = new TreePathScanner[Void, Void] {
        override def scan(tree: Tree, p: Void): Void = {
          if (
            tree != null && startOf(tree) >= 0 &&
            startOf(tree) <= start && end <= endOf(tree)
          ) {
            val path = new TreePath(getCurrentPath, tree)
            if (tree.isInstanceOf[ExpressionTree]) result = path :: result
          }
          if (tree != null && startOf(tree) <= end && start <= endOf(tree))
            super.scan(tree, p)
          else null
        }
      }
      scanner.scan(new TreePath(cu), null)
      result
    }

    // Skips parts that are not values on their own, e.g. the method name in a
    // call, the type in `new Foo()` or a type/package qualifier.
    private def isExtractableAtCursor(path: TreePath): Boolean = {
      val leaf = path.getLeaf
      val parent = path.getParentPath.getLeaf
      val isCallee = parent match {
        case call: MethodInvocationTree => call.getMethodSelect eq leaf
        case newClass: NewClassTree => newClass.getIdentifier eq leaf
        case _ => false
      }
      // a plain variable is not worth extracting, prefer the enclosing call
      val isVariable = leaf.isInstanceOf[IdentifierTree]
      !isCallee && !isVariable && !isTypeOrPackage(path)
    }

    private def isTypeOrPackage(path: TreePath): Boolean =
      path.getLeaf match {
        case _: IdentifierTree | _: MemberSelectTree =>
          trees.getElement(path) match {
            case _: TypeElement | _: PackageElement => true
            case _ => false
          }
        case _ => false
      }

    /**
     * The statement before which the declaration is inserted, if moving the
     * expression there evaluates it at the same point and exactly once.
     */
    private def enclosingStatement(exprPath: TreePath): Option[TreePath] =
      if (isTypeOrPackage(exprPath)) None
      else climb(exprPath.getLeaf, exprPath)

    @tailrec
    private def climb(expr: Tree, child: TreePath): Option[TreePath] = {
      val parentPath = child.getParentPath
      if (parentPath == null) None
      else {
        val parent = parentPath.getLeaf
        val leaf = child.getLeaf
        if (!evaluatedFirst(parent, leaf) || !keepsEvaluation(parent, leaf))
          None
        else
          parent match {
            case statement: StatementTree =>
              Option.when(
                isInsertionPoint(parentPath, statement, expr, leaf)
              )(parentPath)
            case _ => climb(expr, parentPath)
          }
      }
    }

    // `leaf` is evaluated once and unconditionally whenever `parent` is
    private def keepsEvaluation(parent: Tree, leaf: Tree): Boolean =
      parent match {
        case cond: ConditionalExpressionTree => cond.getCondition eq leaf
        case binary: BinaryTree
            if binary.getKind == Tree.Kind.CONDITIONAL_AND ||
              binary.getKind == Tree.Kind.CONDITIONAL_OR =>
          binary.getLeftOperand eq leaf
        case assign: AssignmentTree => assign.getVariable ne leaf
        case assign: CompoundAssignmentTree => assign.getVariable ne leaf
        case unary: UnaryTree => !isIncrement(unary.getKind)
        case switch: SwitchExpressionTree => switch.getExpression eq leaf
        case newClass: NewClassTree => newClass.getClassBody ne leaf
        case _: LambdaExpressionTree | _: ClassTree | _: MethodTree |
            _: CaseTree =>
          false
        case _ => true
      }

    private def isInsertionPoint(
        path: TreePath,
        statement: StatementTree,
        expr: Tree,
        leaf: Tree
    ): Boolean = {
      val inBlock = path.getParentPath.getLeaf match {
        case _: BlockTree => true
        // `case X:` groups statements, `case X -> stmt` does not
        case caseTree: CaseTree =>
          caseTree.getCaseKind == CaseTree.CaseKind.STATEMENT
        case _ => false
      }
      val allowed = statement match {
        case exprStatement: ExpressionStatementTree =>
          // extracting the whole statement leaves no expression behind, and
          // nothing can precede `this(...)` or `super(...)`
          (exprStatement.getExpression ne expr) &&
          !isConstructorCall(exprStatement.getExpression)
        case variable: VariableTree => variable.getInitializer eq leaf
        case loop: EnhancedForLoopTree => loop.getExpression eq leaf
        case _ =>
          statement.getKind match {
            case Tree.Kind.IF | Tree.Kind.RETURN | Tree.Kind.THROW |
                Tree.Kind.SWITCH | Tree.Kind.SYNCHRONIZED | Tree.Kind.YIELD =>
              true
            case _ => false
          }
      }
      inBlock && allowed
    }

    private def isConstructorCall(expr: ExpressionTree): Boolean =
      expr match {
        case call: MethodInvocationTree =>
          call.getMethodSelect match {
            case id: IdentifierTree =>
              val name = id.getName.toString
              name == "this" || name == "super"
            case _ => false
          }
        case _ => false
      }

    // Everything evaluated before `leaf` inside `parent` has no side effects,
    // so evaluating `leaf` earlier doesn't change the observable order.
    private def evaluatedFirst(parent: Tree, leaf: Tree): Boolean = {
      val leafStart = startOf(leaf)
      directChildren(parent).forall { sibling =>
        (sibling eq leaf) || startOf(sibling) < 0 ||
        startOf(sibling) >= leafStart || isPure(sibling)
      }
    }

    private def isPure(tree: Tree): Boolean =
      tree match {
        case _: IdentifierTree | _: LiteralTree => true
        case select: MemberSelectTree => isPure(select.getExpression)
        case paren: ParenthesizedTree => isPure(paren.getExpression)
        case cast: TypeCastTree => isPure(cast.getExpression)
        case instanceOf: InstanceOfTree => isPure(instanceOf.getExpression)
        case binary: BinaryTree =>
          isPure(binary.getLeftOperand) && isPure(binary.getRightOperand)
        case unary: UnaryTree =>
          !isIncrement(unary.getKind) && isPure(unary.getExpression)
        case access: ArrayAccessTree =>
          isPure(access.getExpression) && isPure(access.getIndex)
        case _: ExpressionTree => false
        // types, modifiers and other non-expression parts
        case _ => true
      }

    private def isIncrement(kind: Tree.Kind): Boolean =
      kind == Tree.Kind.PREFIX_INCREMENT || kind == Tree.Kind.PREFIX_DECREMENT ||
        kind == Tree.Kind.POSTFIX_INCREMENT || kind == Tree.Kind.POSTFIX_DECREMENT

    private def directChildren(parent: Tree): List[Tree] = {
      val children = mutable.ListBuffer.empty[Tree]
      val scanner = new TreeScanner[Void, Void] {
        private var inside = false
        override def scan(tree: Tree, p: Void): Void = {
          if (tree != null) {
            if (inside) children += tree
            else {
              inside = true
              tree.accept(this, p)
              inside = false
            }
          }
          null
        }
      }
      scanner.scan(parent, null)
      children.toList
    }

    private def ancestors(path: TreePath): List[TreePath] =
      if (path == null) Nil else path :: ancestors(path.getParentPath)

    private def offsets(range: l.Range): Option[(Int, Int)] =
      for {
        start <- offset(range.getStart)
        end <- offset(range.getEnd)
        if start < end
      } yield {
        // ignore whitespace around the selection
        var s = start
        var e = end
        while (s < e && Character.isWhitespace(text.charAt(s))) s += 1
        while (e > s && Character.isWhitespace(text.charAt(e - 1))) e -= 1
        (s, e)
      }

    private def offset(pos: l.Position): Option[Int] = {
      var line = 0
      var index = 0
      while (line < pos.getLine && index >= 0) {
        index = text.indexOf('\n', index) match {
          case -1 => -1
          case i => i + 1
        }
        line += 1
      }
      Option.when(index >= 0)(index + pos.getCharacter).filter(_ <= text.length)
    }

    private def indentation(offset: Int): String = {
      val lineStart = text.lastIndexOf('\n', offset - 1) + 1
      text.substring(lineStart).takeWhile(c => c == ' ' || c == '\t')
    }

    private def baseName(expr: Tree): String = {
      val raw = expr match {
        case call: MethodInvocationTree =>
          val method = call.getMethodSelect match {
            case select: MemberSelectTree => select.getIdentifier.toString
            case id: IdentifierTree => id.getName.toString
            case _ => ""
          }
          List("get", "is", "to")
            .collectFirst {
              case prefix
                  if method.length > prefix.length &&
                    method.startsWith(prefix) &&
                    method.charAt(prefix.length).isUpper =>
                method.substring(prefix.length)
            }
            .getOrElse(method)
        case newClass: NewClassTree =>
          newClass.getIdentifier.toString.takeWhile(_ != '<').split('.').last
        case paren: ParenthesizedTree => baseName(paren.getExpression)
        case _ => ""
      }
      val name =
        if (raw.isEmpty) "value"
        else raw.head.toLower.toString + raw.tail
      if (javax.lang.model.SourceVersion.isName(name)) name else "value"
    }

    /**
     * Names that the new local variable could clash with or shadow: variables
     * declared or referenced in the enclosing method (or class member).
     */
    private def usedNames(statementPath: TreePath): Set[String] = {
      val member = ancestors(statementPath)
        .find(p =>
          p.getParentPath != null && p.getParentPath.getLeaf
            .isInstanceOf[ClassTree]
        )
        .getOrElse(statementPath)
        .getLeaf
      val names = mutable.Set.empty[String]
      val scanner = new TreeScanner[Void, Void] {
        override def visitVariable(tree: VariableTree, p: Void): Void = {
          names += tree.getName.toString
          super.visitVariable(tree, p)
        }
        override def visitIdentifier(tree: IdentifierTree, p: Void): Void = {
          names += tree.getName.toString
          super.visitIdentifier(tree, p)
        }
        override def visitMethodInvocation(
            tree: MethodInvocationTree,
            p: Void
        ): Void = {
          // the callee name is a method, which doesn't clash with a variable
          tree.getMethodSelect match {
            case _: IdentifierTree =>
            case select => scan(select, p)
          }
          scan(tree.getTypeArguments, p)
          scan(tree.getArguments, p)
        }
      }
      scanner.scan(member, null)
      names.toSet
    }

    private def uniqueName(base: String, taken: Set[String]): String =
      if (!taken(base)) base
      else
        Iterator.from(1).map(i => s"$base$i").find(name => !taken(name)).get
  }

  private def isValueType(kind: TypeKind): Boolean =
    kind match {
      case TypeKind.VOID | TypeKind.ERROR | TypeKind.NONE | TypeKind.NULL |
          TypeKind.PACKAGE | TypeKind.EXECUTABLE | TypeKind.OTHER |
          TypeKind.MODULE | TypeKind.INTERSECTION | TypeKind.UNION =>
        false
      case _ => true
    }

  private def isWritable(tpe: String): Boolean =
    tpe.nonEmpty &&
      !tpe.contains("#") &&
      !tpe.contains("anonymous") &&
      !tpe.contains("capture") &&
      !tpe.contains("<any>") &&
      !tpe.contains("<nulltype>")
}
