package scala.meta.internal.kpc

import java.lang
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util
import java.util.Optional
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutorService
import java.util.concurrent.ScheduledExecutorService
import java.util.function.Supplier

import scala.jdk.CollectionConverters._
import scala.util.Try
import scala.util.control.NonFatal

import scala.meta.internal.pc.DefinitionResultImpl
import scala.meta.internal.pc.EmptySymbolSearch
import scala.meta.internal.pc.PresentationCompilerConfigImpl
import scala.meta.pc.AutoImportsResult
import scala.meta.pc.DefinitionResult
import scala.meta.pc.HoverSignature
import scala.meta.pc.OffsetParams
import scala.meta.pc.PresentationCompiler
import scala.meta.pc.PresentationCompilerConfig
import scala.meta.pc.RangeParams
import scala.meta.pc.SymbolSearch
import scala.meta.pc.VirtualFileParams

import com.intellij.psi.PsiElement
import org.eclipse.lsp4j
import org.eclipse.lsp4j.CompletionItem
import org.eclipse.lsp4j.CompletionList
import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.DiagnosticSeverity
import org.eclipse.lsp4j.DocumentHighlight
import org.eclipse.lsp4j.SelectionRange
import org.eclipse.lsp4j.SignatureHelp
import org.eclipse.lsp4j.TextEdit
import org.jetbrains.kotlin.analysis.api.components.KaDiagnosticCheckerFilter
import org.jetbrains.kotlin.analysis.api.diagnostics.KaSeverity
import org.jetbrains.kotlin.analysis.api.renderer.types.impl.KaTypeRendererForSource
import org.jetbrains.kotlin.idea.references.ReferenceUtilsKt
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.types.Variance
import org.slf4j.Logger
import org.slf4j.helpers.NOPLogger

/**
 * Presentation compiler for Kotlin on the Kotlin Analysis API (K2) in
 * standalone mode. Supports hover, definition, completion and diagnostics.
 */
case class KotlinPresentationCompiler(
    override val buildTargetId: String = "",
    classpath: Seq[Path] = Nil,
    sources: Supplier[util.List[Path]] = () => util.Collections.emptyList(),
    options: Seq[String] = Nil,
    search: SymbolSearch = EmptySymbolSearch,
    config: PresentationCompilerConfig = PresentationCompilerConfigImpl(),
    executor: Option[ExecutorService] = None,
    logger: Logger = NOPLogger.NOP_LOGGER
) extends PresentationCompiler {

  def this() = this(buildTargetId = "")

  /**
   * The classpath with kotlin-stdlib. A target without it (a fallback, a
   * Java target, a stdlib jar that is not built yet) gets the stdlib that
   * this compiler runs with.
   */
  private lazy val fullClasspath: Seq[Path] =
    if (
      classpath.exists(p =>
        p.getFileName.toString.startsWith("kotlin-stdlib") && Files.exists(p)
      )
    )
      classpath
    else classpath ++ KotlinPresentationCompiler.stdlibJar

  private lazy val session = new KotlinCompilerSession(
    fullClasspath,
    () => sources.get().asScala.toSeq,
    Paths.get(System.getProperty("java.home")),
    options
  )

  private val definitions = new KotlinDefinitionProvider(search)

  // A restart drops it: a compile can add classes to classpath directories.
  @volatile private var completion =
    new KotlinCompletionProvider(new LibraryNames(fullClasspath))

  private def async[T](default: T)(f: => T): CompletableFuture[T] = {
    val task: Supplier[T] = { () =>
      try f
      catch {
        case NonFatal(e) =>
          logger.error("Kotlin presentation compiler request failed", e)
          default
      }
    }
    executor match {
      case Some(e) => CompletableFuture.supplyAsync(task, e)
      case None => CompletableFuture.supplyAsync(task)
    }
  }

  /**
   * Runs `f` on the file of `params`. A request that is cancelled while it
   * waits for an earlier request gets `default` without analysis. With
   * `timeout`, the request also gets `default` after the configured delay.
   */
  private def onFile[T](
      params: VirtualFileParams,
      default: T,
      timeout: Boolean = false
  )(
      f: (KtFile, KotlinCompilerSession#Snapshot) => T
  ): CompletableFuture[T] = {
    val path = Paths.get(params.uri())
    session.update(path, params.text())
    val result = new CompletableFuture[T]()
    def isCanceled = params.token().isCanceled || result.isDone
    async(default) {
      session
        .withFile(path, params.text(), () => isCanceled) { (file, snapshot) =>
          if (isCanceled) default else f(file, snapshot)
        }
        .getOrElse(default)
    }.whenComplete { (r, e) =>
      if (e == null) result.complete(r) else result.completeExceptionally(e)
    }
    if (timeout)
      result.completeOnTimeout(
        default,
        config.timeoutDelay(),
        config.timeoutUnit()
      )
    else result
  }

  // ---------------------------------------------------------------- hover

  private val noHover = Optional.empty[HoverSignature]()

  override def hover(
      params: OffsetParams
  ): CompletableFuture[Optional[HoverSignature]] =
    onFile(params, noHover, timeout = true) { (file, _) =>
      Kt.analyze(file) { s =>
        val hover = KtPsi.referenceAt(file, params.offset()) match {
          case Some(ref) =>
            val symbol = Option(
              s.resolveToSymbol(ReferenceUtilsKt.getMainReference(ref))
            )
            val expr: KtExpression = ref.getParent match {
              case call: KtCallExpression => call
              case _ => ref
            }
            val tpe = Option(s.getExpressionType(expr)).map(t =>
              s.render(
                t,
                KaTypeRendererForSource.INSTANCE.getWITH_SHORT_NAMES,
                Variance.INVARIANT
              )
            )
            Some(
              (
                symbol.flatMap(KotlinHover.signature(s, _)),
                tpe,
                ref: PsiElement
              )
            )
          case None =>
            KtPsi.declarationAt(file, params.offset()).map { decl =>
              (
                KotlinHover.signature(s, s.getSymbol(decl)),
                None,
                decl: PsiElement
              )
            }
        }
        hover match {
          case Some((signature, tpe, element))
              if signature.isDefined || tpe.isDefined =>
            Optional.of(
              KotlinHover(
                tpe,
                signature,
                Some(KtPsi.range(file.getText, element.getTextRange)),
                config.hoverContentType()
              ): HoverSignature
            )
          case _ => Optional.empty[HoverSignature]()
        }
      }
    }

  // ---------------------------------------------------------------- definition

  override def definition(
      params: OffsetParams
  ): CompletableFuture[DefinitionResult] =
    onFile(params, DefinitionResultImpl.empty) { (file, snapshot) =>
      definitions.definition(file, snapshot, params)
    }

  override def typeDefinition(
      params: OffsetParams
  ): CompletableFuture[DefinitionResult] =
    onFile(params, DefinitionResultImpl.empty) { (file, snapshot) =>
      definitions.typeDefinition(file, snapshot, params)
    }

  // ---------------------------------------------------------------- completion

  override def complete(
      params: OffsetParams
  ): CompletableFuture[CompletionList] =
    onFile(params, new CompletionList(), timeout = true) { (file, snapshot) =>
      completion.complete(file, snapshot, params)
    }

  // ---------------------------------------------------------------- diagnostics

  override def didChange(
      params: VirtualFileParams
  ): CompletableFuture[util.List[Diagnostic]] =
    if (!params.shouldReturnDiagnostics()) {
      session.update(Paths.get(params.uri()), params.text())
      CompletableFuture.completedFuture(util.Collections.emptyList())
    } else
      onFile(params, util.Collections.emptyList[Diagnostic]()) {
        (file, snapshot) =>
          Kt.analyze(file) { s =>
            s.collectDiagnostics(
              file,
              KaDiagnosticCheckerFilter.ONLY_COMMON_CHECKERS
            ).asScala
              .toList
              // A copy of an edited file is in a module of its own.
              .filterNot(d =>
                d.getFactoryName == "SEALED_INHERITOR_IN_DIFFERENT_MODULE" &&
                  snapshot.isCopy(file)
              )
              .flatMap { d =>
                d.getTextRanges.asScala.headOption.map { r =>
                  val diagnostic = new Diagnostic(
                    KtPsi.range(file.getText, r),
                    d.getDefaultMessage,
                    severity(d.getSeverity),
                    "kotlin"
                  )
                  diagnostic.setCode(d.getFactoryName)
                  diagnostic
                }
              }
              .asJava
          }
      }

  private def severity(s: KaSeverity): DiagnosticSeverity = s match {
    case KaSeverity.ERROR => DiagnosticSeverity.Error
    case KaSeverity.WARNING => DiagnosticSeverity.Warning
    case _ => DiagnosticSeverity.Information
  }

  override def didClose(uri: URI): Unit = session.didClose(Paths.get(uri))

  // ---------------------------------------------------------------- not supported yet

  override def completionItemResolve(
      item: CompletionItem,
      symbol: String
  ): CompletableFuture[CompletionItem] = CompletableFuture.completedFuture(item)

  override def signatureHelp(
      params: OffsetParams
  ): CompletableFuture[SignatureHelp] =
    CompletableFuture.completedFuture(new SignatureHelp())

  override def prepareRename(
      params: OffsetParams
  ): CompletableFuture[Optional[lsp4j.Range]] =
    CompletableFuture.completedFuture(Optional.empty())

  override def rename(
      params: OffsetParams,
      name: String
  ): CompletableFuture[util.List[TextEdit]] =
    CompletableFuture.completedFuture(util.Collections.emptyList())

  override def documentHighlight(
      params: OffsetParams
  ): CompletableFuture[util.List[DocumentHighlight]] =
    CompletableFuture.completedFuture(util.Collections.emptyList())

  override def getTasty(
      targetUri: URI,
      isHttpEnabled: Boolean
  ): CompletableFuture[String] = CompletableFuture.completedFuture("")

  override def autoImports(
      name: String,
      params: OffsetParams,
      isExtension: lang.Boolean
  ): CompletableFuture[util.List[AutoImportsResult]] =
    CompletableFuture.completedFuture(util.Collections.emptyList())

  override def implementAbstractMembers(
      params: OffsetParams
  ): CompletableFuture[util.List[TextEdit]] =
    CompletableFuture.completedFuture(util.Collections.emptyList())

  override def insertInferredType(
      params: OffsetParams
  ): CompletableFuture[util.List[TextEdit]] =
    CompletableFuture.completedFuture(util.Collections.emptyList())

  override def extractMethod(
      range: RangeParams,
      extractionPos: OffsetParams
  ): CompletableFuture[util.List[TextEdit]] =
    CompletableFuture.completedFuture(util.Collections.emptyList())

  override def convertToNamedArguments(
      params: OffsetParams,
      argIndices: util.List[Integer]
  ): CompletableFuture[util.List[TextEdit]] =
    CompletableFuture.completedFuture(util.Collections.emptyList())

  override def semanticdbTextDocument(
      filename: URI,
      code: String
  ): CompletableFuture[Array[Byte]] =
    CompletableFuture.completedFuture(Array.emptyByteArray)

  override def selectionRange(
      params: util.List[OffsetParams]
  ): CompletableFuture[util.List[SelectionRange]] =
    CompletableFuture.completedFuture(util.Collections.emptyList())

  // ---------------------------------------------------------------- lifecycle

  override def shutdown(): Unit = session.shutdown()
  override def restart(): Unit = {
    completion = new KotlinCompletionProvider(new LibraryNames(fullClasspath))
    session.restart()
  }
  override def diagnosticsForDebuggingPurposes(): util.List[String] =
    util.Collections.emptyList()
  override def isLoaded: Boolean = true
  override def scalaVersion(): String = "kotlin"

  override def withSearch(search: SymbolSearch): PresentationCompiler =
    copy(search = search)
  override def withExecutorService(
      executorService: ExecutorService
  ): PresentationCompiler = copy(executor = Some(executorService))
  override def withLogger(logger: Logger): PresentationCompiler =
    copy(logger = logger)
  override def withScheduledExecutorService(
      scheduledExecutorService: ScheduledExecutorService
  ): PresentationCompiler = this
  override def withConfiguration(
      config: PresentationCompilerConfig
  ): PresentationCompiler = copy(config = config)
  override def withWorkspace(workspace: Path): PresentationCompiler = this

  override def newInstance(
      buildTargetIdentifier: String,
      classpath: util.List[Path],
      options: util.List[String]
  ): PresentationCompiler =
    copy(
      buildTargetId = buildTargetIdentifier,
      classpath = classpath.asScala.toSeq,
      options = options.asScala.toSeq
    )

  override def newInstance(
      buildTargetIdentifier: String,
      classpath: util.List[Path],
      options: util.List[String],
      sources: Supplier[util.List[Path]]
  ): PresentationCompiler =
    copy(
      buildTargetId = buildTargetIdentifier,
      classpath = classpath.asScala.toSeq,
      options = options.asScala.toSeq,
      sources = sources
    )
}

object KotlinPresentationCompiler {

  /**
   * The kotlin-stdlib jar that this compiler runs with. The Analysis API jar
   * also has the classes of kotlin-stdlib, so the jar of `kotlin.Unit` can be
   * the Analysis API jar.
   */
  lazy val stdlibJar: Option[Path] =
    getClass.getClassLoader
      .getResources("kotlin/Unit.class")
      .asScala
      .filter(_.getProtocol == "jar")
      .flatMap(url =>
        Try(Paths.get(URI.create(url.getPath.split("!/")(0)))).toOption
      )
      .find(_.getFileName.toString.startsWith("kotlin-stdlib"))
}
