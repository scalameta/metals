package scala.meta.internal.metals.codeactions

import scala.concurrent.ExecutionContext
import scala.concurrent.Future

import scala.meta.internal.metals.*
import scala.meta.internal.metals.MetalsEnrichments.*
import scala.meta.internal.metals.clients.language.MetalsLanguageClient
import scala.meta.internal.parsing.JavaTrees
import scala.meta.internal.parsing.Trees
import scala.meta.io.AbsolutePath
import scala.meta.pc.CancelToken

import org.eclipse.lsp4j as l

final class CodeActionProvider(
    compilers: Compilers,
    workspace: AbsolutePath,
    buffers: Buffers,
    buildTargets: BuildTargets,
    scalafixProvider: ScalafixProvider,
    trees: Trees,
    javaTrees: JavaTrees,
    diagnostics: Diagnostics,
    languageClient: MetalsLanguageClient,
    clientConfig: ClientConfiguration,
)(using ec: ExecutionContext) {

  private val allActions: List[CodeAction] = List(
    new ImplementAbstractMembers(compilers),
    new ImportMissingSymbolQuickFix(compilers, buildTargets),
    new SourceAddMissingImports(compilers, buildTargets, diagnostics),
    new CreateNewSymbol(compilers, languageClient),
    new ActionableDiagnostic(),
    new ExplainDiagnostic(
      compilers,
      workspace,
      languageClient,
      clientConfig,
      buildTargets,
    ),
    new StringActions(trees),
    new RemoveInfixRefactor(trees),
    new ExtractRenameMember(trees, languageClient, buffers),
    new SourceOrganizeImports(scalafixProvider, buildTargets, diagnostics),
    new OrganizeImportsQuickFix(scalafixProvider, buildTargets, diagnostics),
    new InsertInferredType(trees, compilers, languageClient),
    new PatternMatchRefactor(trees),
    new RewriteBracesParensCodeAction(trees),
    new ExtractValueCodeAction(trees, buffers),
    new CreateCompanionObjectCodeAction(trees, buffers),
    new ExtractMethodCodeAction(trees, compilers),
    new InlineValueCodeAction(trees, javaTrees, compilers, languageClient),
    new ConvertToNamedArguments(trees, compilers),
    new FlatMapToForComprehensionCodeAction(trees, buffers),
    new FilterMapToCollectCodeAction(trees, compilers),
    new MillifyDependencyCodeAction(buffers),
    new MillifyScalaCliDependencyCodeAction(buffers),
    new ConvertCommentCodeAction(buffers, trees),
    new RemoveInvalidImportQuickFix(trees, buildTargets),
    new SourceRemoveInvalidImports(trees, buildTargets, diagnostics),
    new ConvertToNamedLambdaParameters(trees, compilers),
    new AddMissingOverrideAnnotation(javaTrees, buffers),
    new RemoveUnusedJavaImport(buffers),
    new JavaSourceOrganizeImports(buffers),
    new RemoveRedundantCast(javaTrees, buffers),
    new SuppressWarnings(javaTrees, buffers),
    new GenerateConstructors(javaTrees, buffers),
    new GenerateGettersSetters(javaTrees, buffers),
    new GenerateEqualsHashCodeToString(javaTrees, buffers),
    new AddMissingReturnStatement(javaTrees, buffers),
    new ChangeVariableType(compilers),
    new JavaExtractMethodCodeAction(javaTrees, compilers),
    new JavaExtractTypeToFile(javaTrees, buffers),
    new JavaReplaceVarWithType(compilers, javaTrees),
    new JavaReplaceTypeWithVar(compilers, javaTrees),
    new JavaExtractValueCodeAction(compilers, javaTrees),
  )

  def actionsForParams(params: l.CodeActionParams): List[CodeAction] = {
    val path = params.getTextDocument.getUri.toAbsolutePath
    val supportedCodeActions = compilers.supportedCodeActions(path)
    val isScala = path.filename.isScala
    val isJava = path.isJavaFilename
    allActions
      .filter(action =>
        (!isScala && !isJava) || (isScala && action.isScala) || (isJava && action.isJava)
      )
      .filter(_.maybeCodeActionId.forall(supportedCodeActions.contains))
  }

  def codeActions(
      params: l.CodeActionParams,
      token: CancelToken,
  )(using ExecutionContext): Future[Seq[l.CodeAction]] = {
    val requestedKinds = Option(params.getContext.getOnly).map(_.asScala.toList)
    def isRequestedKind(action: CodeAction): Boolean =
      requestedKinds match {
        case Some(only) =>
          only.exists(requestedKind => action.kind.startsWith(requestedKind))
        case None => true
      }

    val actions = actionsForParams(params).collect {
      case action if isRequestedKind(action) =>
        action.contribute(params, token)
    }

    Future.sequence(actions).map(_.flatten)
  }

  def executeCommands(
      params: l.ExecuteCommandParams,
      token: CancelToken,
  ): Future[Unit] = {
    val running = for {
      action <- allActions
      actionCommand <- action.command
      data <- actionCommand.unapply(params)
    } yield action.handleCommand(data, token)
    Future.sequence(running).map(_ => ())
  }

  /**
   * Resolved command inside a code action lazily.
   */
  def resolveCodeAction(
      resolvedAction: l.CodeAction,
      token: CancelToken,
  ): Future[l.CodeAction] = {
    val resolved = for {
      action <- allActions
    } yield action.resolveCodeAction(resolvedAction, token)

    resolved.collectFirst { case Some(resolved) =>
      resolved
    } match {
      case None => Future.successful(resolvedAction)
      case Some(resolvingAction) => resolvingAction
    }
  }

  val allActionCommandsIds: Set[String] =
    allActions.flatMap(_.command).map(_.id).toSet

}
