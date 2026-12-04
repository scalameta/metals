package scala.meta.internal.jpc

import javax.lang.model.`type`.DeclaredType
import javax.lang.model.element.Element
import javax.lang.model.element.ElementKind
import javax.lang.model.element.ElementKind.METHOD
import javax.lang.model.element.Modifier
import javax.lang.model.util.Types

import scala.annotation.tailrec
import scala.collection.mutable
import scala.jdk.CollectionConverters._

import scala.meta.internal.pc.AutoImportsResultImpl
import scala.meta.pc.AutoImportsResult
import scala.meta.pc.OffsetParams

import com.sun.source.tree.AnnotationTree
import com.sun.source.tree.ClassTree
import com.sun.source.tree.IdentifierTree
import com.sun.source.tree.InstanceOfTree
import com.sun.source.tree.MemberReferenceTree
import com.sun.source.tree.MemberReferenceTree.ReferenceMode
import com.sun.source.tree.MemberSelectTree
import com.sun.source.tree.MethodInvocationTree
import com.sun.source.tree.MethodTree
import com.sun.source.tree.NewArrayTree
import com.sun.source.tree.NewClassTree
import com.sun.source.tree.Tree.Kind
import com.sun.source.tree.TypeCastTree
import com.sun.source.tree.VariableTree
import com.sun.source.tree.WildcardTree
import com.sun.source.util.JavacTask
import com.sun.source.util.TreePath
import com.sun.source.util.Trees

class JavaAutoImportProvider(
    val compiler: JavaMetalsCompiler,
    val params: OffsetParams
) {
  private val NameStartRegex = """^(\w+).*""".r

  def autoImports(name: String): List[AutoImportsResult] =
    withPath() { (_, trees, path) =>
      findImports(name, path, trees)(_ => true)
    }.getOrElse(Nil)

  def autoImportsForQualifier(): Option[(String, List[AutoImportsResult])] =
    withPath(visitConstructorIdentifier = true) { (task, trees, path) =>
      selectedMember(path).map { case (qualifier, member, acceptsKind) =>
        val scope = trees.getScope(path)
        val elements = task.getElements()
        val types = task.getTypes()
        val imports = findImports(qualifier, path, trees) { fqn =>
          Option(elements.getTypeElement(fqn)).exists { candidate =>
            candidate.asType() match {
              case declaredType: DeclaredType =>
                def isAccessible(element: Element): Boolean =
                  trees.isAccessible(scope, element, declaredType)

                def resolvesMember(
                    matchesKind: ElementKind => Boolean
                ): Boolean =
                  resolvesStaticMember(candidate, member, types)(
                    matchesKind,
                    isAccessible
                  )

                trees.isAccessible(scope, candidate) &&
                ((acceptsKind(METHOD) &&
                  elements.getAllMembers(candidate).asScala.exists { element =>
                    element.getKind == METHOD &&
                    element.getSimpleName.contentEquals(member) &&
                    isStatic(element) &&
                    isAccessible(element)
                  }) ||
                  (acceptsKind(ElementKind.FIELD) &&
                    resolvesMember(_.isField)) ||
                  (acceptsKind(ElementKind.CLASS) &&
                    resolvesMember(isMemberType)))
              case _ => false
            }
          }
        }
        (qualifier, imports)
      }
    }.flatten

  private def isStatic(element: Element): Boolean =
    element.getModifiers.contains(Modifier.STATIC)

  private def isMemberType(kind: ElementKind): Boolean =
    kind.isClass || kind.isInterface

  private def resolvesStaticMember(
      owner: Element,
      name: String,
      types: Types
  )(
      matchesKind: ElementKind => Boolean,
      isAccessible: Element => Boolean
  ): Boolean = {
    val visited = mutable.Set.empty[Element]
    val accessible = List.newBuilder[Element]

    def visit(current: Element): Unit =
      if (visited.add(current)) {
        val declaration = current.getEnclosedElements.asScala.find { element =>
          matchesKind(element.getKind) &&
          element.getSimpleName.contentEquals(name)
        }
        declaration match {
          case Some(member) =>
            if (isAccessible(member)) accessible += member
          case None =>
            types.directSupertypes(current.asType()).asScala.foreach { parent =>
              visit(types.asElement(parent))
            }
        }
      }

    visit(owner)
    accessible.result() match {
      case List(member) => isStatic(member)
      case _ => false
    }
  }

  private def withPath[T](visitConstructorIdentifier: Boolean = false)(
      run: (JavacTask, Trees, TreePath) => T
  ): Option[T] = {
    params.checkCanceled()
    val compile = compiler.compilationTask(params).withAnalyzePhase()
    params.checkCanceled()
    val task = compile.task
    val trees = Trees.instance(task)
    val scanner = new JavaTreeScanner(
      compiler.logger,
      task,
      compile.cu,
      visitConstructorIdentifier
    )
    val offset = params.offset()
    val position = CursorPosition(offset, offset, offset)
    compiler.compilerTreeNode(scanner, position).map(run(task, trees, _))
  }

  private def findImports(
      name: String,
      path: TreePath,
      trees: Trees
  )(isCandidate: String => Boolean): List[AutoImportsResult] = {
    val query = name match {
      case NameStartRegex(prefix) => prefix
      case _ => name
    }
    (for {
      fqn <- compiler.doSearch(query)
      // Only suggest imports for exact matches
      if fqn.endsWith(s".$name") && isCandidate(fqn)
      edit = new JavaAutoImportEditor(path, trees, fqn).textEdit()
      pkg = fqn.split('.').dropRight(1).mkString(".")
    } yield AutoImportsResultImpl(
      pkg,
      List(edit).asJava,
      java.util.Optional.empty()
    )).toList
  }

  private def selectedMember(
      path: TreePath
  ): Option[(String, String, ElementKind => Boolean)] = {
    val selectionPath = path.getLeaf match {
      case _: IdentifierTree => path.getParentPath
      case _ => path
    }
    selectionPath.getLeaf match {
      case member: MemberSelectTree
          if !selectionPath.asScala.exists(_.getKind == Kind.IMPORT) =>
        member.getExpression match {
          case qualifier: IdentifierTree =>
            Some(
              (
                qualifier.getName.toString,
                member.getIdentifier.toString,
                expectedKinds(selectionPath)
              )
            )
          case _ => None
        }
      case _ => None
    }
  }

  private def expectedKinds(path: TreePath): ElementKind => Boolean =
    path.getParentPath.getLeaf match {
      case call: MethodInvocationTree if call.getMethodSelect == path.getLeaf =>
        _ == METHOD
      case _ if isTypePosition(path) =>
        isMemberType
      case _: MemberSelectTree | _: MemberReferenceTree =>
        kind => kind.isField || isMemberType(kind)
      case _ => _.isField
    }

  @tailrec
  private def isTypePosition(path: TreePath): Boolean = {
    val leaf = path.getLeaf
    val parent = path.getParentPath
    parent.getLeaf match {
      case selection: MemberSelectTree =>
        selection.getIdentifier.toString match {
          case "class" | "this" | "super" => true
          case _ => isTypePosition(parent)
        }
      case variable: VariableTree => variable.getType == leaf
      case method: MethodTree =>
        method.getReturnType == leaf || method.getThrows.contains(leaf)
      case declaration: ClassTree =>
        declaration.getExtendsClause == leaf ||
        declaration.getImplementsClause.contains(leaf) ||
        declaration.getPermitsClause.contains(leaf)
      case annotation: AnnotationTree => annotation.getAnnotationType == leaf
      case cast: TypeCastTree => cast.getType == leaf
      case test: InstanceOfTree => test.getType == leaf
      case array: NewArrayTree => array.getType == leaf
      case constructor: NewClassTree =>
        constructor.getIdentifier == leaf ||
        constructor.getTypeArguments.contains(leaf)
      case call: MethodInvocationTree => call.getTypeArguments.contains(leaf)
      case reference: MemberReferenceTree =>
        (reference.getMode == ReferenceMode.NEW &&
          reference.getQualifierExpression == leaf) ||
        Option(reference.getTypeArguments).exists(_.contains(leaf))
      case _: WildcardTree => true
      case typeTree =>
        typeTree.getKind match {
          case Kind.ANNOTATED_TYPE | Kind.ARRAY_TYPE | Kind.INTERSECTION_TYPE |
              Kind.PARAMETERIZED_TYPE | Kind.TYPE_PARAMETER | Kind.UNION_TYPE =>
            true
          case _ => false
        }
    }
  }
}
