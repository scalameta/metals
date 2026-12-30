package scala.meta.internal.kpc

import scala.jdk.CollectionConverters._

import scala.meta.pc.OffsetParams

import com.intellij.psi.util.PsiTreeUtil
import org.eclipse.lsp4j
import org.eclipse.lsp4j.CompletionItem
import org.eclipse.lsp4j.CompletionItemKind
import org.eclipse.lsp4j.CompletionList
import org.eclipse.lsp4j.TextEdit
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.components.KaCompletionExtensionCandidateChecker
import org.jetbrains.kotlin.analysis.api.components.KaExtensionApplicabilityResult
import org.jetbrains.kotlin.analysis.api.components.KaUseSiteVisibilityChecker
import org.jetbrains.kotlin.analysis.api.projectStructure.DanglingFilesKt
import org.jetbrains.kotlin.analysis.api.scopes.KaScope
import org.jetbrains.kotlin.analysis.api.symbols.KaCallableSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaClassSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaClassifierSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaDeclarationSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaFunctionSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaPackageSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaSymbolVisibility
import org.jetbrains.kotlin.analysis.api.symbols.markers.KaNamedSymbol
import org.jetbrains.kotlin.idea.references.ReferenceUtilsKt
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtImportDirective
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtPsiFactory
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtUserType
import org.jetbrains.kotlin.renderer.RenderingUtilsKt

/**
 * Completion on a copy of the file with a name inserted at the caret, so
 * that `u.` parses as a member selection.
 */
private[kpc] final class KotlinCompletionProvider(libraryNames: LibraryNames) {

  private val Dummy = "MetalsKotlinCompletionDummy"

  def complete(
      file: KtFile,
      snapshot: KotlinCompilerSession#Snapshot,
      params: OffsetParams
  ): CompletionList = {
    val text = params.text()
    val offset = params.offset()
    val copy = new KtPsiFactory(snapshot.project, false).createFile(
      file.getName,
      text.substring(0, offset) + Dummy + text.substring(offset)
    )
    DanglingFilesKt.setContextModule(copy, snapshot.sourceModule)
    val items = Kt.analyze(copy) { s =>
      KtPsi.referenceAt(copy, offset).toList.flatMap { ref =>
        // The caret can be inside a name: only the text before it counts.
        val name = ref.getReferencedName
        val prefix = name.substring(0, math.max(name.indexOf(Dummy), 0))
        def matches(name: Name) = name.asString.startsWith(prefix)
        // In `a.b()` the selector of `a.` is the call, not the name.
        val selector = ref.getParent match {
          case call: KtCallExpression if call.getCalleeExpression == ref =>
            call
          case _ => ref
        }
        val found = selector.getParent match {
          case qualified: KtQualifiedExpression
              if qualified.getSelectorExpression == selector =>
            val receiver = qualified.getReceiverExpression
            qualifierOf(s, receiver) match {
              case Some(pkg: KaPackageSymbol) =>
                val inImport = PsiTreeUtil.getParentOfType(
                  ref,
                  classOf[KtImportDirective]
                ) != null
                packageMembers(s, copy, ref, pkg, matches, inImport)
              case qualifier =>
                members(s, copy, ref, receiver, qualifier, matches)
            }
          // `java.util.Lis@@` in a type: only classes and packages.
          case tpe: KtUserType if tpe.getQualifier != null =>
            val visible =
              s.createUseSiteVisibilityChecker(s.getSymbol(copy), null, ref)
            val qualifier = Option(tpe.getQualifier.getReferenceExpression)
              .flatMap(qualifierOf(s, _))
            val items = qualifier match {
              case Some(pkg: KaPackageSymbol) =>
                packageMembers(s, copy, ref, pkg, matches, inImport = false)
              case Some(cls: KaClassSymbol) =>
                staticMembers(s, visible, cls, matches)
              case _ => Nil
            }
            items.filter(item =>
              item.getKind == CompletionItemKind.Class ||
                item.getKind == CompletionItemKind.Module
            )
          case _ => scopeNames(s, copy, ref, matches)
        }
        // In `` `wh@@` `` the user already typed the backticks.
        val inBackticks = ref.getText.startsWith("`")
        if (inBackticks)
          found.foreach(item => item.setInsertText(item.getLabel))
        // The edit replaces the whole name, also the part after the caret.
        if (name.contains(Dummy)) {
          val quote = if (inBackticks) 1 else 0
          val start = ref.getTextRange.getStartOffset + quote
          val end = ref.getTextRange.getEndOffset - Dummy.length -
            (if (ref.getText.endsWith("`")) 1 else 0)
          val replaced = new lsp4j.Range(
            KtPsi.position(text, start),
            KtPsi.position(text, math.max(start, end))
          )
          found.foreach { item =>
            val newText = Option(item.getInsertText).getOrElse(item.getLabel)
            item.setTextEdit(
              lsp4j.jsonrpc.messages.Either.forLeft(
                new TextEdit(replaced, newText)
              )
            )
          }
        }
        found
      }
    }
    val unique = items.groupBy(_.getLabel).values.map(_.head).toList
    new CompletionList(false, unique.sortBy(_.getLabel).asJava)
  }

  private def members(
      s: KaSession,
      file: KtFile,
      ref: KtNameReferenceExpression,
      receiver: KtExpression,
      qualifier: Option[KaSymbol],
      matches: Name => Boolean
  ): List[CompletionItem] = {
    val receiverType = Option(s.getExpressionType(receiver))
    val visible =
      s.createUseSiteVisibilityChecker(s.getSymbol(file), receiver, ref)
    val memberItems = for {
      tpe <- receiverType.toList
      scope <- Option(s.getScope(tpe)).toList
      signature <- Kt.toList(scope.getCallableSignatures(Kt.predicate(matches)))
      symbol = signature.getSymbol.asInstanceOf[KaCallableSymbol]
      if visible.isVisible(symbol)
    } yield callableItem(s, symbol)
    val staticItems = qualifier.toList.flatMap {
      case cls: KaClassSymbol => staticMembers(s, visible, cls, matches)
      case _ => Nil
    }
    val checker = s.createExtensionCandidateChecker(file, ref, receiver)
    val extensionItems = for {
      callable <- callables(s, file, scopesAt(s, file, ref), matches)
      if callable.isExtension && isApplicable(checker, callable) &&
        visible.isVisible(callable)
    } yield callableItem(s, callable)
    memberItems ++ staticItems ++ extensionItems
  }

  /** Nested classes, Java statics and enum entries of `cls`. */
  private def staticMembers(
      s: KaSession,
      visible: KaUseSiteVisibilityChecker,
      cls: KaClassSymbol,
      matches: Name => Boolean
  ): List[CompletionItem] = {
    val scope = s.getStaticMemberScope(cls)
    Kt.toList(scope.classifiers(Kt.predicate(matches)))
      .filter(visible.isVisible(_))
      .map(classifierItem) ++
      Kt.toList(scope.callables(Kt.predicate(matches)))
        .filter(visible.isVisible(_))
        .map(callableItem(s, _))
  }

  /** The symbol that `receiver` names, as `java.util` in `java.util.List`. */
  private def qualifierOf(
      s: KaSession,
      receiver: KtExpression
  ): Option[KaSymbol] = {
    val name = receiver match {
      case q: KtQualifiedExpression => q.getSelectorExpression
      case e => e
    }
    name match {
      case r: KtNameReferenceExpression =>
        Option(s.resolveToSymbol(ReferenceUtilsKt.getMainReference(r)))
      case _ => None
    }
  }

  /** Classes, top-level callables and subpackages of `pkg`. */
  private def packageMembers(
      s: KaSession,
      file: KtFile,
      ref: KtNameReferenceExpression,
      pkg: KaPackageSymbol,
      matches: Name => Boolean,
      inImport: Boolean
  ): List[CompletionItem] = {
    val scope = s.getPackageScope(pkg)
    val visible = s.createUseSiteVisibilityChecker(s.getSymbol(file), null, ref)
    val names = libraryNames(pkg.getFqName.asString).toList
      .map(Name.identifier)
      .filter(matches)
      .asJava
    val classifiers = (Kt.toList(scope.classifiers(Kt.predicate(matches))) ++
      Kt.toList(scope.classifiers(names)).filter(isUsable))
      .filter(visible.isVisible(_))
    // An import can name an extension; an expression can call it only on a
    // receiver.
    val callables = (Kt.toList(scope.callables(Kt.predicate(matches))) ++
      Kt.toList(scope.callables(names)).filter(isUsable))
      .filter(c => (inImport || !c.isExtension) && visible.isVisible(c))
    val packages = Kt
      .toList(scope.getPackageSymbols(Kt.predicate(matches)))
      .map(p =>
        nameItem(Some(p.getFqName.shortName), CompletionItemKind.Module)
      )
    classifiers.map(classifierItem) ++ callables.map(callableItem(s, _)) ++
      packages
  }

  private val DefaultImports = List(
    "kotlin", "kotlin.annotation", "kotlin.collections", "kotlin.comparisons",
    "kotlin.io", "kotlin.ranges", "kotlin.sequences", "kotlin.text",
    "kotlin.jvm"
  )

  private def scopeNames(
      s: KaSession,
      file: KtFile,
      ref: KtNameReferenceExpression,
      matches: Name => Boolean
  ): List[CompletionItem] = {
    val scopes = scopesAt(s, file, ref)
    val classifiers =
      scopes.flatMap(scope =>
        Kt.toList(scope.classifiers(Kt.predicate(matches)))
      ) ++
        libraryScopes(s, file, matches).flatMap { case (scope, names) =>
          Kt.toList(scope.classifiers(names.asJava)).filter(isUsable)
        }
    // Without a receiver, an extension applies to an implicit receiver, such
    // as `this` in `x.run { ... }`.
    val checker = s.createExtensionCandidateChecker(file, ref, null)
    val visible = s.createUseSiteVisibilityChecker(s.getSymbol(file), null, ref)
    callables(s, file, scopes, matches)
      .filter(c => !c.isExtension || isApplicable(checker, c))
      .filter(visible.isVisible(_))
      .map(callableItem(s, _)) ++
      classifiers.filter(visible.isVisible(_)).map(classifierItem(_))
  }

  private def isApplicable(
      checker: KaCompletionExtensionCandidateChecker,
      callable: KaCallableSymbol
  ): Boolean =
    !checker
      .computeApplicability(callable)
      .isInstanceOf[KaExtensionApplicabilityResult.NonApplicable]

  private def scopesAt(
      s: KaSession,
      file: KtFile,
      ref: KtNameReferenceExpression
  ): List[KaScope] =
    s.scopeContext(file, ref).getScopes.asScala.toList.map(_.getScope)

  /** Callables in `scopes` and in the libraries. */
  private def callables(
      s: KaSession,
      file: KtFile,
      scopes: List[KaScope],
      matches: Name => Boolean
  ): List[KaCallableSymbol] =
    scopes.flatMap(scope =>
      Kt.toList(scope.callables(Kt.predicate(matches)))
    ) ++ libraryScopes(s, file, matches).flatMap { case (scope, names) =>
      Kt.toList(scope.callables(names.asJava)).filter(isUsable)
    }

  /** A library declaration that code outside the library can use. */
  private def isUsable(symbol: KaDeclarationSymbol): Boolean =
    symbol.getVisibility == KaSymbolVisibility.PUBLIC ||
      symbol.getVisibility == KaSymbolVisibility.PROTECTED

  /**
   * Scopes of the packages that `file` sees without a qualifier, each with
   * the library names in it that match. A scope lists library declarations
   * only by their exact names.
   */
  private def libraryScopes(
      s: KaSession,
      file: KtFile,
      matches: Name => Boolean
  ): List[(KaScope, List[Name])] = {
    val starImports = file.getImportDirectives.asScala.toList
      .filter(_.isAllUnder)
      .flatMap(d => Option(d.getImportedFqName))
      .map(_.asString)
    val packages =
      file.getPackageFqName.asString :: DefaultImports ++ starImports
    for {
      pkg <- packages.distinct
      names = libraryNames(pkg).toList.map(Name.identifier).filter(matches)
      if names.nonEmpty
      symbol <- Option(s.findPackage(new FqName(pkg))).toList
    } yield s.getPackageScope(symbol) -> names
  }

  private def callableItem(s: KaSession, symbol: KaCallableSymbol) = {
    val name = symbol match {
      case named: KaNamedSymbol => Option(named.getName)
      case _ => Option(symbol.getCallableId).map(_.getCallableName)
    }
    val item = nameItem(
      name,
      if (symbol.isInstanceOf[KaFunctionSymbol]) CompletionItemKind.Method
      else CompletionItemKind.Property
    )
    KotlinHover
      .signature(s, symbol)
      .foreach(sig => item.setDetail(sig.linesIterator.toList.last))
    item
  }

  private def classifierItem(symbol: KaClassifierSymbol) =
    nameItem(Option(symbol.getName), CompletionItemKind.Class)

  /** Inserts a keyword or a name with spaces in backticks. */
  private def nameItem(name: Option[Name], kind: CompletionItemKind) = {
    val item = new CompletionItem(name.fold("")(_.asString))
    name.foreach(n => item.setInsertText(RenderingUtilsKt.render(n, false)))
    item.setKind(kind)
    item
  }
}
