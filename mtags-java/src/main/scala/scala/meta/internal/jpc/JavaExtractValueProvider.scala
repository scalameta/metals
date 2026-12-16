package scala.meta.internal.jpc

import javax.lang.model.`type`.ArrayType
import javax.lang.model.`type`.DeclaredType
import javax.lang.model.`type`.TypeKind
import javax.lang.model.`type`.TypeMirror
import javax.lang.model.`type`.WildcardType
import javax.lang.model.element.ElementKind
import javax.lang.model.element.Modifier
import javax.lang.model.element.PackageElement
import javax.lang.model.element.TypeElement
import javax.lang.model.element.VariableElement

import scala.annotation.tailrec
import scala.collection.mutable
import scala.jdk.CollectionConverters._

import scala.meta.pc.OffsetParams

import com.sun.source.tree._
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
 * lambda bodies or field initializers.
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

    def edits(): Option[List[l.TextEdit]] = for {
      exprPath <- selectedExpression()
      statementPath <- enclosingStatement(exprPath)
      // `int a = 1, b = a + f();` has several statements starting at one spot
      if !sharesStart(statementPath)
      // the binding of `o instanceof String s` has to stay visible to the statement
      if !introducesBinding(exprPath.getLeaf)
      tpe <- Option(trees.getTypeMirror(exprPath))
      if isValueType(tpe.getKind)
      if isDenotable(tpe)
      // `byte b = 1` compiles only while `1` stays a constant in place
      if targetType(exprPath).forall(isAssignableFromVariable(tpe, _))
      if keepsOrder(statementPath, exprPath)
      shortener = JavaTypeShortener.forPath(
        cu,
        exprPath,
        compilation.task.getElements
      )
      rendered = shortener.shorten(tpe)
      if isWritable(rendered)
      expr = exprPath.getLeaf
      exprStart = startOf(expr)
      exprEnd = endOf(expr)
      statementStart = startOf(statementPath.getLeaf)
      name = uniqueName(baseName(expr), usedNames())
      declaration =
        s"$rendered $name = ${text.substring(exprStart, exprEnd)};"
      newText = declaration + "\n" + indentation(statementStart) +
        text.substring(statementStart, exprStart) + name
      edit = new l.TextEdit(
        Positions.toLspRange(cu.getLineMap, statementStart, exprEnd, text),
        newText
      )
    } yield JavaAutoImportEditor
      .imports(text, shortener.newImports)
      .toList :+ edit

    // javac keeps the constant value in the type of `1`, which a variable loses
    private def isAssignableFromVariable(
        tpe: TypeMirror,
        target: TypeMirror
    ): Boolean = {
      val types = compilation.task.getTypes
      val variableType =
        if (tpe.getKind.isPrimitive) types.getPrimitiveType(tpe.getKind)
        else tpe
      types.isAssignable(variableType, target)
    }

    /** The declared type the expression has to be assignable to, if any. */
    private def targetType(path: TreePath): Option[TypeMirror] = {
      val parentPath = path.getParentPath
      val leaf = path.getLeaf
      parentPath.getLeaf match {
        case _: ParenthesizedTree => targetType(parentPath)
        // only the branches share the type of the whole conditional
        case conditional: ConditionalExpressionTree
            if conditional.getCondition ne leaf =>
          targetType(parentPath)
        case variable: VariableTree if variable.getInitializer eq leaf =>
          Option(trees.getTypeMirror(parentPath))
        case assign: AssignmentTree if assign.getExpression eq leaf =>
          Option(
            trees.getTypeMirror(new TreePath(parentPath, assign.getVariable))
          )
        case array: NewArrayTree =>
          trees.getTypeMirror(parentPath) match {
            case tpe: ArrayType
                if array.getInitializers != null &&
                  array.getInitializers.asScala.exists(_ eq leaf) =>
              Some(tpe.getComponentType)
            case _ => None
          }
        case _: ReturnTree => returnType(parentPath)
        case _ => None
      }
    }

    @tailrec
    private def returnType(path: TreePath): Option[TypeMirror] =
      if (path == null) None
      else
        path.getLeaf match {
          case method: MethodTree if method.getReturnType != null =>
            Option(
              trees.getTypeMirror(new TreePath(path, method.getReturnType))
            )
          case _: LambdaExpressionTree => None
          case _ => returnType(path.getParentPath)
        }

    /**
     * Moving the expression before the statement also moves it before whatever
     * the statement evaluates first, which has to be unaffected by that.
     */
    private def keepsOrder(
        statementPath: TreePath,
        exprPath: TreePath
    ): Boolean = {
      val exprStart = startOf(exprPath.getLeaf)
      val movesEffects = hasEffects(exprPath.getLeaf)
      var safe = true
      new TreePathScanner[Void, Void] {
        override def scan(tree: Tree, p: Void): Void = {
          if (safe && tree != null && startOf(tree) < exprStart) {
            val evaluatedFirst = endOf(tree) <= exprStart
            if (evaluatedFirst && isEffect(tree)) safe = false
            else if (
              evaluatedFirst && movesEffects &&
              isMutableRead(new TreePath(getCurrentPath, tree))
            ) safe = false
            else super.scan(tree, p)
          }
          null
        }
      }.scan(statementPath, null)
      safe
    }

    private def isEffect(tree: Tree): Boolean =
      tree match {
        case _: MethodInvocationTree | _: NewClassTree | _: AssignmentTree |
            _: CompoundAssignmentTree =>
          true
        case unary: UnaryTree => isIncrementOrDecrement(unary)
        case _ => false
      }

    private def hasEffects(expr: Tree): Boolean = {
      var found = false
      new TreeScanner[Void, Void] {
        override def scan(tree: Tree, p: Void): Void = {
          if (tree != null && isEffect(tree)) found = true
          super.scan(tree, p)
        }
      }.scan(expr, null)
      found
    }

    // a field or array element that a method call could change
    private def isMutableRead(path: TreePath): Boolean =
      path.getLeaf match {
        case _: ArrayAccessTree => true
        case _: IdentifierTree | _: MemberSelectTree =>
          trees.getElement(path) match {
            case variable: VariableElement =>
              variable.getKind == ElementKind.FIELD &&
              !variable.getModifiers.contains(Modifier.FINAL)
            case _ => false
          }
        case _ => false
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

    // `super` is only valid as the qualifier of a member
    private def isSuper(tree: Tree): Boolean =
      tree match {
        case id: IdentifierTree => id.getName.toString == "super"
        case select: MemberSelectTree =>
          select.getIdentifier.toString == "super"
        case _ => false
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
      if (isTypeOrPackage(exprPath) || isSuper(exprPath.getLeaf)) None
      else climb(exprPath.getLeaf, exprPath)

    @tailrec
    private def climb(expr: Tree, child: TreePath): Option[TreePath] = {
      val parentPath = child.getParentPath
      if (parentPath == null) None
      else {
        val parent = parentPath.getLeaf
        val leaf = child.getLeaf
        if (!keepsEvaluation(parent, leaf)) None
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
        case unary: UnaryTree => !isIncrementOrDecrement(unary)
        case switch: SwitchExpressionTree => switch.getExpression eq leaf
        case newClass: NewClassTree => newClass.getClassBody ne leaf
        case _: LambdaExpressionTree | _: ClassTree | _: MethodTree |
            _: CaseTree =>
          false
        case _ => true
      }

    private def isIncrementOrDecrement(unary: UnaryTree): Boolean =
      unary.getKind match {
        case Tree.Kind.PREFIX_INCREMENT | Tree.Kind.PREFIX_DECREMENT |
            Tree.Kind.POSTFIX_INCREMENT | Tree.Kind.POSTFIX_DECREMENT =>
          true
        case _ => false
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
            case id: IdentifierTree if id.getName.toString == "this" => true
            case select => isSuper(select)
          }
        case _ => false
      }

    private def offsets(range: l.Range): Option[(Int, Int)] = {
      def offset(pos: l.Position): Int =
        text.linesWithSeparators.take(pos.getLine).map(_.length).sum +
          pos.getCharacter
      val start = offset(range.getStart)
      val end = offset(range.getEnd)
      // ignore whitespace around the selection
      val selected = text.slice(start, end)
      val trimmedStart = start + selected.length - selected.stripLeading.length
      Option.when(selected.trim.nonEmpty)(
        (trimmedStart, trimmedStart + selected.trim.length)
      )
    }

    private def sharesStart(statementPath: TreePath): Boolean = {
      val siblings = statementPath.getParentPath.getLeaf match {
        case block: BlockTree => block.getStatements.asScala.toList
        case caseTree: CaseTree => caseTree.getStatements.asScala.toList
        case _ => Nil
      }
      siblings.count(startOf(_) == startOf(statementPath.getLeaf)) > 1
    }

    private def lineStart(offset: Int): Int =
      text.lastIndexOf('\n', offset - 1) + 1

    private def introducesBinding(expr: Tree): Boolean = {
      var found = false
      new TreeScanner[Void, Void] {
        override def visitBindingPattern(
            tree: BindingPatternTree,
            p: Void
        ): Void = {
          found = true
          null
        }
      }.scan(expr, null)
      found
    }

    private def indentation(offset: Int): String = {
      text.substring(lineStart(offset)).takeWhile(c => c == ' ' || c == '\t')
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

    /** Names the new variable must not clash with or shadow. */
    private def usedNames(): Set[String] = {
      val names = mutable.Set.empty[String]
      new TreeScanner[Void, Void] {
        override def visitVariable(tree: VariableTree, p: Void): Void = {
          names += tree.getName.toString
          super.visitVariable(tree, p)
        }

        override def visitIdentifier(tree: IdentifierTree, p: Void): Void = {
          names += tree.getName.toString
          null
        }

        // a callee name is a method, which doesn't clash with a variable
        override def visitMethodInvocation(
            tree: MethodInvocationTree,
            p: Void
        ): Void = {
          tree.getMethodSelect match {
            case _: IdentifierTree =>
            case select => scan(select, p)
          }
          scan(tree.getArguments, p)
        }
      }.scan(cu, null)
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
      !tpe.contains("capture") &&
      !tpe.contains("<any>") &&
      !tpe.contains("<nulltype>")
}
