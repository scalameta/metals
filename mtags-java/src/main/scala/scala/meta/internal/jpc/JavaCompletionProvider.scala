package scala.meta.internal.jpc

import javax.lang.model.`type`.ArrayType
import javax.lang.model.`type`.DeclaredType
import javax.lang.model.`type`.TypeVariable
import javax.lang.model.element.Element
import javax.lang.model.element.ElementKind
import javax.lang.model.element.ExecutableElement
import javax.lang.model.element.Modifier
import javax.lang.model.element.TypeElement
import javax.lang.model.element.VariableElement

import scala.annotation.tailrec
import scala.jdk.CollectionConverters._

import scala.meta.internal.metals.CompilerVirtualFileParams
import scala.meta.internal.mtags.CommonMtagsEnrichments._
import scala.meta.internal.pc.CompletionFuzzy
import scala.meta.internal.pc.CompletionItemData
import scala.meta.pc.OffsetParams

import com.sun.source.tree.ClassTree
import com.sun.source.tree.CompilationUnitTree
import com.sun.source.tree.IdentifierTree
import com.sun.source.tree.MemberSelectTree
import com.sun.source.tree.MethodTree
import com.sun.source.tree.Scope
import com.sun.source.tree.Tree.Kind._
import com.sun.source.util.JavacTask
import com.sun.source.util.TreePath
import com.sun.source.util.Trees
import com.sun.tools.javac.code.Type.PackageType
import org.eclipse.lsp4j.CompletionItem
import org.eclipse.lsp4j.CompletionItemKind
import org.eclipse.lsp4j.CompletionList
import org.eclipse.lsp4j.InsertTextFormat
import org.eclipse.{lsp4j => l}

class JavaCompletionProvider(
    compiler: JavaMetalsCompiler,
    params: OffsetParams,
    isCompletionSnippetsEnabled: Boolean
) {
  private val includeDetailInLabel =
    compiler.metalsConfig.isDetailIncludedInLabel
  private lazy val nextIsWhitespace =
    params.offset() < params.text().length() &&
      params.text().charAt(params.offset()).isWhitespace

  private lazy val compile = {
    val textWithSemicolon =
      if (nextIsWhitespace)
        params.text().substring(0, params.offset()) +
          ";" +
          params.text().substring(params.offset())
      else params.text()
    compiler
      .compilationTask(
        CompilerVirtualFileParams(
          params.uri(),
          textWithSemicolon,
          params.token()
        )
      )
      .withAnalyzePhase()
  }

  lazy val scanner: JavaTreeScanner =
    new JavaTreeScanner(compiler.logger, compile.task, compile.cu)

  private lazy val node: Option[TreePath] = {
    val position =
      CursorPosition(params.offset(), params.offset(), params.offset())
    compiler.compilerTreeNode(scanner, position)
  }

  // end offset of the identifier being completed, might be after the cursor
  // if completion is triggered in the middle of an identifier
  private lazy val identifierEnd: Int =
    node.map(inferIdentEnd).getOrElse(params.offset())

  lazy val identifier = extractIdentifier.toLowerCase
  def completions(): CompletionList = {
    val task = compile.task
    node match {
      case Some(n) =>
        val items = n.getLeaf.getKind match {
          case MEMBER_SELECT =>
            completeMemberSelect(task, n).distinct
          case IDENTIFIER =>
            completeIdentifier(task, n).distinct ++ keywords(n)
          case NEW_CLASS =>
            completeIdentifier(
              task,
              n,
              elementFilter = _.getKind() == ElementKind.CONSTRUCTOR
            ).distinct
          case _ =>
            keywords(n)
        }
        items.zipWithIndex.foreach { case (item, idx) =>
          item.setSortText(f"${idx}%05d")
        }
        new CompletionList(items.asJava)
      case None => new CompletionList()
    }
  }

  private def identifierScore(element: Element): Int = {
    val name = element.getSimpleName().toString().toLowerCase()
    name.indexOf(identifier) match {
      case 0 => 0
      case -1 => 2
      case _ => 1
    }
  }

  private val defaultMembers = Set(
    "clone", "finalize", "getClass", "hashCode", "equals", "toString", "notify",
    "notifyAll", "wait"
  )

  private def memberScore(element: Element, containingElement: Element): Int = {
    var score = 0
    identifierScore(element) match {
      case 0 => score = score | (1 << 28)
      case 1 => score = score | (1 << 27)
      case _ =>
    }
    if (element.getEnclosingElement() == containingElement) {
      score = score | (1 << 26)
    }
    if (!defaultMembers.contains(element.getSimpleName().toString())) {
      score = score | (1 << 25)
    }
    -score
  }

  private def completeMemberSelect(
      task: JavacTask,
      path: TreePath
  ): List[CompletionItem] = {
    val typeAnalyzer = new JavaTypeAnalyzer(task)
    val select = path.getLeaf.asInstanceOf[MemberSelectTree]
    val newPath = new TreePath(path, select.getExpression)
    val memberType = typeAnalyzer.typeMirror(newPath)
    val isSuperAccess = select.getExpression match {
      case id: IdentifierTree => id.getName.toString == "super"
      case _ => false
    }

    val trees = Trees.instance(task)
    val exprElem = trees.getElement(newPath)

    val isStaticContext =
      exprElem != null && (exprElem.getKind match {
        case ElementKind.CLASS | ElementKind.INTERFACE | ElementKind.ENUM |
            ElementKind.ANNOTATION_TYPE | ElementKind.TYPE_PARAMETER =>
          true
        case _ => false
      })

    memberType match {
      case dt: DeclaredType =>
        completeDeclaredTypeMembers(
          task,
          dt,
          path,
          isSuperAccess,
          isStaticContext
        )
      case _: ArrayType => completeArrayType()
      case tv: TypeVariable => completeTypeVariable(task, tv, path)
      case pkg: PackageType =>
        completePackageType(task, pkg)
      case _ => Nil
    }
  }

  private def completeIdentifier(
      task: JavacTask,
      path: TreePath,
      elementFilter: Element => Boolean = _ => true
  ): List[CompletionItem] =
    completeFromScope(task, path, elementFilter)

  private def completeFromScope(
      task: JavacTask,
      path: TreePath,
      elementFilter: Element => Boolean
  ): List[CompletionItem] = {
    val trees = Trees.instance(task)
    val scope = trees.getScope(path)

    val scopeCompletion =
      JavaScopeVisitor.scopeMembers(task, scope, trees, path)
    val identifier = extractIdentifier
    val items = List.newBuilder[CompletionItem]

    val isStaticContext = Option(scope.getEnclosingMethod()) match {
      case None => false
      case Some(method) => method.getModifiers.contains(Modifier.STATIC)
    }

    items ++= scopeCompletion
      .sortBy(el => identifierScore(el))
      .iterator
      .filter(elementFilter)
      .filter(element =>
        // If we're in a static context, filter out instance methods/fields
        !isStaticContext || (element.getKind match {
          case ElementKind.METHOD | ElementKind.FIELD =>
            element.getModifiers.contains(Modifier.STATIC)
          case _ =>
            true
        })
      )
      .map(completionItem)
      .filter(item => CompletionFuzzy.matches(identifier, item.getLabel))

    val inScope = scopeCompletion.map(_.toString()).toSet
    autoImportItems(
      identifier,
      inScope,
      path,
      trees,
      (elem, item) => {
        if (!inScope.contains(elem) && isAccessible(task, trees, scope, elem)) {
          items += item
        }
      }
    )

    items.result()
  }

  private def isAccessible(
      task: JavacTask,
      trees: Trees,
      scope: Scope,
      fqn: String
  ): Boolean = {
    Option(task.getElements.getTypeElement(fqn)) match {
      case Some(typeElement) => trees.isAccessible(scope, typeElement)
      case None =>
        fqn.lastIndexOf('.') match {
          case -1 => false
          case lastDot =>
            Option(
              task.getElements.getTypeElement(fqn.substring(0, lastDot))
            ) match {
              case None => false
              case Some(parentClass) =>
                parentClass.getEnclosedElements.asScala
                  .find(_.getSimpleName.toString == fqn.substring(lastDot + 1))
                  .exists(member =>
                    trees.isAccessible(
                      scope,
                      member,
                      task.getTypes.getDeclaredType(parentClass)
                    )
                  )
            }
        }
    }
  }

  private def autoImportItems(
      query: String,
      inScope: Set[String],
      path: TreePath,
      trees: Trees,
      onMatch: (String, CompletionItem) => Unit
  ): Unit = {
    val simpleNamesInScope = inScope.map(_.split('.').last)
    compiler.doSearch(query).filter(fqn => !inScope.contains(fqn)).foreach {
      fqn =>
        val parts = fqn.split('.')
        val simpleName = parts.last
        val isSimpleNameInScope = simpleNamesInScope.contains(simpleName)
        val insertText =
          if (isSimpleNameInScope) fqn else simpleName
        val packageName = parts.dropRight(1).mkString(".")
        val item = new l.CompletionItem()
        item.setKind(CompletionItemKind.Class)
        if (includeDetailInLabel) {
          item.setLabel(s"${simpleName} - ${packageName}")
        } else {
          item.setLabel(simpleName)
          item.setDetail(packageName)
        }
        val edit = new l.TextEdit(
          new l.Range(
            Positions.toLspPosition(
              scanner.root.getLineMap(),
              params.offset() - identifier.length(),
              params.text()
            ),
            Positions.toLspPosition(
              scanner.root.getLineMap(),
              identifierEnd,
              params.text()
            )
          ),
          insertText
        )
        item.setTextEdit(edit)
        item.setKind(CompletionItemKind.Class)
        // TODO?: move auto-import computation to completionItem/resolve so we
        // don't compute this eagerly for all items here.
        if (!isSimpleNameInScope && !isSamePackage(path, fqn)) {
          val additionalEdit =
            new JavaAutoImportEditor(path, trees, fqn).textEdit()
          item.setAdditionalTextEdits(List(additionalEdit).asJava)
        }
        onMatch(fqn, item)
        item
    }
  }

  private def isSamePackage(
      path: TreePath,
      fqn: String
  ): Boolean = {
    val pathPackageName = Option(path.getCompilationUnit)
      .flatMap(cu => Option(cu.getPackageName))
      .fold("")(_.toString)
    val packageName = fqn.lastIndexOf('.') match {
      case -1 => ""
      case idx => fqn.substring(0, idx)
    }
    packageName.equals(pathPackageName)
  }

  private def textEdit(
      params: OffsetParams,
      identifier: String,
      insertText: String
  ): l.TextEdit = {
    val edit = new l.TextEdit(
      new l.Range(
        Positions.toLspPosition(
          scanner.root.getLineMap(),
          Math.max(0, params.offset() - identifier.length()),
          params.text()
        ),
        Positions.toLspPosition(
          scanner.root.getLineMap(),
          identifierEnd,
          params.text()
        )
      ),
      insertText
    )
    edit
  }

  private def completePackageType(
      task: JavacTask,
      pkg: PackageType
  ): List[CompletionItem] = {
    val pkgElement = task.getElements().getPackageOf(pkg.asElement())
    val v = new JavaCompletionSearchVisitor()
    compiler.search.search(
      pkgElement.getQualifiedName().toString(),
      this.compiler.buildTargetId,
      v
    )
    val fuzzyMatches = List.newBuilder[CompletionItem]
    v.visitedFQN.foreach { fqn =>
      val elem = task.getElements().getTypeElement(fqn)
      if (elem != null) {
        val item = completionItem(elem)
        item.setKind(CompletionItemKind.Class)
        fuzzyMatches += item
      }
    }
    fuzzyMatches.result()
  }

  private def completeDeclaredTypeMembers(
      task: JavacTask,
      declaredType: DeclaredType,
      path: TreePath,
      isSuperAccess: Boolean = false,
      isStaticContext: Boolean = false
  ): List[CompletionItem] = {
    val bannedKinds = Set(
      ElementKind.CONSTRUCTOR,
      ElementKind.STATIC_INIT,
      ElementKind.INSTANCE_INIT
    )
    val declaredElement = declaredType.asElement()
    val members = task.getElements
      .getAllMembers(declaredElement.asInstanceOf[TypeElement])
      .asScala
      .toList

    val trees = Trees.instance(task)
    // For member select, get scope from parent path (the actual access location)
    val scopePath = if (path.getParentPath != null) path.getParentPath else path
    val scope = trees.getScope(scopePath)
    // For `super.` access, also check accessibility through the enclosing
    // class's type. Java's protected-access rule requires the receiver type to
    // be the accessing class or a subtype, so protected members inherited from
    // ancestors (e.g. Object.clone / Object.finalize) become visible when we
    // use the enclosing class as the access type.
    val superAccessType: Option[DeclaredType] =
      if (isSuperAccess)
        Option(scope.getEnclosingClass())
          .map(_.asType().asInstanceOf[DeclaredType])
      else None
    val identifier = extractIdentifier

    val completionItems = members
      .filter { member =>
        val isMatches = CompletionFuzzy.matches(
          identifier,
          member.getSimpleName.toString
        )
        val isAllowedKind = !bannedKinds(member.getKind())
        val isStaticMember = member.getModifiers.contains(Modifier.STATIC)
        val isAccessible =
          trees.isAccessible(scope, member, declaredType) ||
            superAccessType.exists(trees.isAccessible(scope, member, _))

        isMatches && isAllowedKind && isAccessible && (isStaticMember || !isStaticContext)
      }
      .sortBy { element =>
        memberScore(element, declaredElement)
      }
      .map(completionItem)
    completionItems
  }

  private def extractIdentifier: String = {
    val start = inferIdentStart(params.offset(), params.text())
    val end = params.offset()

    params.text().substring(start, end)
  }

  private def keywords(path: TreePath): List[CompletionItem] = {
    val identifier = extractIdentifier
    val level = keywordLevel(path)

    JavaKeyword.all
      .collect {
        case keyword
            if keyword.level == level && CompletionFuzzy.matches(
              identifier,
              keyword.name
            ) =>
          keyword.name
      }
      .map { keyword =>
        val item = new CompletionItem(keyword)
        item.setKind(CompletionItemKind.Keyword)
        item
      }

  }

  @tailrec
  private def keywordLevel(path: TreePath): JavaKeyword.Level = {
    if (path == null) JavaKeyword.TopLevel
    else {
      path.getLeaf match {
        case _: MethodTree => JavaKeyword.MethodLevel
        case _: ClassTree => JavaKeyword.ClassLevel
        case _: CompilationUnitTree => JavaKeyword.TopLevel
        case _ => keywordLevel(path.getParentPath)
      }
    }
  }

  private def completeArrayType(): List[CompletionItem] = {
    val identifier = extractIdentifier
    if (CompletionFuzzy.matches(identifier, "length")) {
      val item = new CompletionItem("length")
      item.setKind(CompletionItemKind.Keyword)
      List(item)
    } else {
      Nil
    }

  }

  @tailrec
  private def completeTypeVariable(
      task: JavacTask,
      typeVariable: TypeVariable,
      path: TreePath
  ): List[CompletionItem] = {
    typeVariable.getUpperBound match {
      case dt: DeclaredType => completeDeclaredTypeMembers(task, dt, path)
      case tv: TypeVariable => completeTypeVariable(task, tv, path)
      case _ => Nil
    }
  }

  private def inferIdentStart(pos: Int, text: String): Int = {
    var i = pos - 1
    while (i >= 0 && Character.isJavaIdentifierPart(text.charAt(i))) {
      i -= 1
    }
    i + 1
  }

  private def inferIdentEnd(path: TreePath): Int =
    path.getLeaf.getKind match {
      // if `;` was inserted at the cursor, the identifier can't extend past it
      case MEMBER_SELECT | IDENTIFIER if !nextIsWhitespace =>
        val end = Trees
          .instance(compile.task)
          .getSourcePositions()
          .getEndPosition(compile.cu, path.getLeaf)
        if (end > params.offset()) end.toInt else params.offset()
      case _ => params.offset()
    }

  private lazy val hasArgumentListAfterCursor: Boolean = {
    var i = identifierEnd
    while (
      i < params.text().length() && Character.isWhitespace(
        params.text().charAt(i)
      )
    ) {
      i += 1
    }
    i < params.text().length() &&
    params.text().charAt(i) == '('
  }

  private def completionItem(element: Element): CompletionItem = {
    val simpleName = element.getKind match {
      case ElementKind.CONSTRUCTOR =>
        element.getEnclosingElement.getSimpleName.toString
      case _ => element.getSimpleName.toString
    }

    val (label, insertText) = element match {
      case e: ExecutableElement if hasArgumentListAfterCursor =>
        (JavaLabels.executableLabel(e), simpleName)
      case e: ExecutableElement
          if isCompletionSnippetsEnabled && e.getParameters.size() > 0 =>
        (JavaLabels.executableLabel(e), s"$simpleName($$0)")
      case e: ExecutableElement =>
        (JavaLabels.executableLabel(e), s"$simpleName()")
      case _ => (simpleName, simpleName)
    }

    val item = new CompletionItem(label)

    if (isCompletionSnippetsEnabled)
      item.setInsertTextFormat(InsertTextFormat.Snippet)
    val identifier = extractIdentifier
    item.setTextEdit(textEdit(params, identifier, insertText))

    val kind = completionKind(element.getKind)
    kind.foreach(item.setKind)

    val detail = element match {
      case v: VariableElement => JavaLabels.typeLabel(v.asType())
      case e: ExecutableElement => JavaLabels.typeLabel(e.asType())
      case t: TypeElement => JavaLabels.typeLabel(t.asType())
      case _ => ""
    }

    item.setDetail(detail)

    // local symbols (`local` + digits, not a package named `local`) have no
    // documentation, so there is nothing to resolve
    val symbol = SemanticdbSymbol.fromElement(element)
    if (!symbol.matches("local\\d+"))
      item.setData(
        CompletionItemData(
          symbol,
          compiler.buildTargetId,
          kind = CompletionItemData.JavaKind
        ).toJson
      )

    item
  }

  private def completionKind(k: ElementKind): Option[CompletionItemKind] =
    k match {
      case ElementKind.CLASS => Some(CompletionItemKind.Class)
      case ElementKind.ENUM => Some(CompletionItemKind.Enum)
      case ElementKind.ANNOTATION_TYPE => Some(CompletionItemKind.Interface)
      case ElementKind.INTERFACE => Some(CompletionItemKind.Interface)
      case ElementKind.CONSTRUCTOR => Some(CompletionItemKind.Constructor)
      case ElementKind.TYPE_PARAMETER => Some(CompletionItemKind.TypeParameter)
      case ElementKind.FIELD => Some(CompletionItemKind.Field)
      case ElementKind.PACKAGE => Some(CompletionItemKind.Module)
      case ElementKind.LOCAL_VARIABLE => Some(CompletionItemKind.Variable)
      case ElementKind.RESOURCE_VARIABLE => Some(CompletionItemKind.Variable)
      case ElementKind.PARAMETER => Some(CompletionItemKind.Property)
      case ElementKind.METHOD => Some(CompletionItemKind.Method)
      case _ => None
    }

}
