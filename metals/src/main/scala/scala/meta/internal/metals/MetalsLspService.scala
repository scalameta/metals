package scala.meta.internal.metals

import java.net.URI
import java.nio.file.*
import java.util
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

import scala.collection.immutable.Nil
import scala.concurrent.ExecutionContextExecutorService
import scala.concurrent.Future
import scala.concurrent.Promise
import scala.concurrent.TimeoutException
import scala.concurrent.duration.*
import scala.util.Failure
import scala.util.Success
import scala.util.Try
import scala.util.control.NonFatal

import scala.meta.infra.Event
import scala.meta.infra.FeatureFlagProvider
import scala.meta.infra.MonitoringClient
import scala.meta.internal.bsp.BspSession
import scala.meta.internal.bsp.ConnectionBspStatus
import scala.meta.internal.builds.BspErrorHandler
import scala.meta.internal.builds.ShellRunner
import scala.meta.internal.implementation.ImplementationProvider
import scala.meta.internal.implementation.Supermethods
import scala.meta.internal.io.FileIO
import scala.meta.internal.metals.MetalsEnrichments.*
import scala.meta.internal.metals.StdReportContext
import scala.meta.internal.metals.callHierarchy.CallHierarchyProvider
import scala.meta.internal.metals.clients.language.ConfiguredLanguageClient
import scala.meta.internal.metals.clients.language.ForwardingMetalsBuildClient
import scala.meta.internal.metals.codeactions.CodeActionProvider
import scala.meta.internal.metals.codelenses.GotoTestCodeLens
import scala.meta.internal.metals.codelenses.RunTestCodeLens
import scala.meta.internal.metals.codelenses.SuperMethodCodeLens
import scala.meta.internal.metals.codelenses.WorksheetCodeLens
import scala.meta.internal.metals.config.UserConfiguration
import scala.meta.internal.metals.debug.BuildTargetClasses
import scala.meta.internal.metals.debug.BuildTargetClassesFinder
import scala.meta.internal.metals.debug.DebugDiscovery
import scala.meta.internal.metals.debug.DebugProvider
import scala.meta.internal.metals.debug.DiscoveryFailures
import scala.meta.internal.metals.doctor.Doctor
import scala.meta.internal.metals.doctor.HeadDoctor
import scala.meta.internal.metals.doctor.MetalsServiceInfo
import scala.meta.internal.metals.findfiles.*
import scala.meta.internal.metals.formatting.OnTypeFormattingProvider
import scala.meta.internal.metals.formatting.RangeFormattingProvider
import scala.meta.internal.metals.mbt.GitVCS
import scala.meta.internal.metals.mbt.MbtBuild
import scala.meta.internal.metals.mbt.MbtBuildServer
import scala.meta.internal.metals.mbt.MbtIndexFilter
import scala.meta.internal.metals.mbt.MbtReferenceProvider
import scala.meta.internal.metals.mbt.MbtWorkspaceSymbolProvider
import scala.meta.internal.metals.newScalaFile.NewFileProvider
import scala.meta.internal.metals.scalacli.ScalaCli
import scala.meta.internal.metals.scalacli.ScalaCliServers
import scala.meta.internal.metals.testProvider.BuildTargetUpdate
import scala.meta.internal.metals.testProvider.TestSuitesProvider
import scala.meta.internal.metals.typeHierarchy.TypeHierarchyProvider
import scala.meta.internal.metals.watcher.FileWatcher
import scala.meta.internal.mtags.*
import scala.meta.internal.parsing.ClassFinderGranularity
import scala.meta.internal.parsing.DocumentLinksProvider
import scala.meta.internal.parsing.DocumentSymbolProvider
import scala.meta.internal.parsing.FoldingRangeProvider
import scala.meta.internal.parsing.JavaTrees
import scala.meta.internal.parsing.Trees
import scala.meta.internal.rename.RenameProvider
import scala.meta.internal.search.SymbolHierarchyOps
import scala.meta.internal.semanticdb.Scala.Symbols
import scala.meta.internal.worksheets.WorksheetProvider
import scala.meta.io.AbsolutePath
import scala.meta.metals.lsp.TextDocumentService
import scala.meta.parsers.ParseException
import scala.meta.pc.CancelToken
import scala.meta.tokenizers.TokenizeException

import ch.epfl.scala.bsp4j as b
import ch.epfl.scala.bsp4j.CompileReport
import com.google.common.collect.HashBiMap
import org.eclipse.lsp4j as l
import org.eclipse.lsp4j.*
import org.eclipse.lsp4j.ExecuteCommandParams
import org.eclipse.lsp4j.jsonrpc.messages.Either as JEither

/**
 * Metals implementation of the Scala Language Service.
 * @param ec
 *  Execution context used for submitting tasks.
 *  This class DOES NOT manage the lifecycle of this execution context.
 * @param sh
 *  Scheduled executor service used for scheduling tasks.
 *  This class DOES NOT manage the lifecycle of this executor.
 * @param serverInputs
 *  Collection of different parameters used by Metals for running.
 *  Their main purpose is allowing for custom behavior in tests.
 * @param workspace
 *  An absolute path to the workspace.
 * @param client
 *  Metals client used for sending notifications to the client.
 *  This class DOES NOT manage the lifecycle of this client.
 *  It is the responsibility of the caller to shut down the client.
 * @param initializeParams
 *  Initialization parameters received from the client in the initialize request,
 *  which is the first request sent to the server by the client.
 */
abstract class MetalsLspService(
    ec: ExecutionContextExecutorService,
    val sh: ScheduledExecutorService,
    serverInputs: MetalsServerInputs,
    val languageClient: ConfiguredLanguageClient,
    initializeParams: InitializeParams,
    val clientConfig: ClientConfiguration,
    val statusBar: StatusBar,
    getFocusedDocument: () => Option[AbsolutePath],
    val timerProvider: TimerProvider,
    val folder: AbsolutePath,
    folderVisibleName: Option[String],
    headDoctor: HeadDoctor,
    bspStatus: BspStatus,
    val workDoneProgress: WorkDoneProgress,
    maxScalaCliServers: Int,
    featureFlags: FeatureFlagProvider,
    val metrics: MonitoringClient,
    moduleStatus: ModuleStatus,
) extends Folder(folder, folderVisibleName, isKnownMetalsProject = true)
    with Cancelable
    with TextDocumentService
    with IndexProviders
    with ModulesService {
  import serverInputs.*

  def focusedDocument: Option[AbsolutePath] = getFocusedDocument()
  def shellRunner: ShellRunner

  def refreshTestSuites(): Unit = testProvider.refreshTestSuites.apply(())
  @volatile
  var userConfig: UserConfiguration = initialUserConfig
  private val mbtJsonPath = folder.resolve(".metals/mbt.json")
  @volatile private var mbtSnapshot = MbtBuild.load(mbtJsonPath.toNIO)
  private var mbtSourceJarTimes = sourceJarTimes(mbtSnapshot.build)
  protected def mbtBuild: MbtBuild = mbtSnapshot.build
  def currentMbtBuild: MbtBuild = mbtBuild
  protected val userConfigPromise: Promise[Unit] = Promise()

  ThreadPools.discardRejectedRunnables("MetalsLanguageServer.sh", sh)
  ThreadPools.discardRejectedRunnables("MetalsLanguageServer.ec", ec)

  def getVisibleName: String = folderVisibleName.getOrElse(folder.filename)

  protected val cancelables = new MutableCancelable()
  val isCancelled = new AtomicBoolean(false)
  val wasInitialized = new AtomicBoolean(false)

  override def cancel(): Unit = {
    if (isCancelled.compareAndSet(false, true)) {
      val buildShutdown = bspSession match {
        case Some(session) => session.shutdown()
        case None => Future.successful(())
      }
      try {
        cancelables.cancel()
      } catch {
        case NonFatal(_) =>
      }
      try buildShutdown.asJava.get(100, TimeUnit.MILLISECONDS)
      catch {
        case _: TimeoutException =>
      }
    }
  }

  implicit val executionContext: ExecutionContextExecutorService = ec

  protected val embedded: Embedded = register(
    new Embedded(folder, workDoneProgress)
  )

  val tables: Tables = register(new Tables(folder, time))

  protected val mainBuildTargetsData = new TargetData

  val buildTargets: BuildTargets =
    BuildTargets.from(folder, mainBuildTargetsData, tables)

  implicit val reports: StdReportContext = new StdReportContext(
    folder.toNIO,
    _.flatMap { uri =>
      for {
        filePath <- Try(AbsolutePath(Paths.get(uri))).toOption
        buildTargetId <- buildTargets.inverseSources(filePath)
        name <- buildTargets.info(buildTargetId).map(_.getDisplayName())
      } yield name
    },
    ReportLevel.fromString(MetalsServerConfig.default.loglevel),
    reportTrackers = List(moduleStatus),
  )

  @volatile var mtags: Mtags = new Mtags()
  val definitionIndex: OnDemandSymbolIndex = newSymbolIndex()
  val symbolDocs = new Docstrings(definitionIndex, () => mtags)
  def javaHome = userConfig.javaHome

  protected val fingerprints = new MutableMd5Fingerprints
  val focusedDocumentBuildTarget =
    new AtomicReference[b.BuildTargetIdentifier]()

  def bspSession: Option[BspSession] = indexer.bspSession
  protected val savedFiles = new ActiveFiles(time)
  protected val recentlyOpenedFiles = new ActiveFiles(time)

  @volatile
  var excludedPackageHandler: ExcludedPackagesHandler =
    ExcludedPackagesHandler.default

  def containsJar(path: AbsolutePath): Boolean = {
    buildTargets.inverseSources(path).nonEmpty ||
    mbtBuild
      .getDependencyModules()
      .asScala
      .exists(_.jarPath.contains(path.toNIO))
  }

  val fileChanges: FileChanges =
    new FileChanges(buildTargets, () => folder, () => userConfig)

  val buildTargetClasses =
    new BuildTargetClasses(
      buildTargets,
      () => compilers,
      definitionIndex,
      () => Some(mbtSymbolSearch),
      workDoneProgress,
      shouldDiscoverMbtClasses = () => discoverMbtClassesFromIndex,
    )

  /**
   * Whether MBT should discover main/test classes from the symbol index.
   * Bazel already declares them in `mbt.json`; Maven, Gradle, and scripts
   * still need index discovery until those importers populate the same fields.
   * Mixed workspaces that also contain Bazel must keep discovery enabled.
   */
  protected def discoverMbtClassesFromIndex: Boolean = true

  val scalaVersionSelector = new ScalaVersionSelector(
    () => userConfig,
    buildTargets,
  )

  protected val downstreamTargets = new PreviouslyCompiledDownsteamTargets

  val sourceMapper: SourceMapper = SourceMapper(
    buildTargets,
    buffers,
  )

  val compilations: Compilations = new Compilations(
    buildTargets,
    buildTargetClasses,
    languageClient,
    refreshTestSuites,
    () => {
      if (clientConfig.isDoctorVisibilityProvider())
        headDoctor.executeRefreshDoctor()
      else ()
    },
    () => Option(focusedDocumentBuildTarget.get()),
    worksheets => onWorksheetChanged(worksheets),
    onStartCompilation,
    () => userConfig,
    downstreamTargets,
    fileChanges,
    clientConfig.initialConfig.enableBestEffort,
  )
  var indexingPromise: Promise[Unit] = Promise[Unit]()
  val initialBuildTargetsReady: Promise[Unit] = Promise[Unit]()
  def workspaceSymbolIndexingPromise: Promise[Unit] = {
    if (userConfig.workspaceSymbolProvider.isMBT) {
      // Don't block on BSP indexing when mbt is enabled.
      Promise.successful[Unit](())
    } else {
      indexingPromise
    }
  }
  def buildServerPromise: Promise[Unit]
  val parseTrees = new BatchedFunction[AbsolutePath, Unit](
    paths =>
      CancelableFuture(
        buildServerPromise.future
          .flatMap(_ => parseTreesAndPublishDiags(paths))
          .ignoreValue,
        Cancelable.empty,
      ),
    "trees",
  )

  protected val trees = new Trees(buffers, scalaVersionSelector)
  protected val javaTrees = new JavaTrees(buffers)

  protected val documentSymbolProvider = new DocumentSymbolProvider(
    trees,
    () => mtags,
    buffers,
    initializeParams.supportsHierarchicalDocumentSymbols,
  )

  protected val foldingRangeProvider = new FoldingRangeProvider(
    trees,
    buffers,
    foldOnlyLines = initializeParams.foldOnlyLines,
    clientConfig.initialConfig.foldingRageMinimumSpan,
    scalaVersionSelector,
  )

  protected lazy val documentLinksProvider =
    new DocumentLinksProvider(
      buffers,
      trees,
      Some(definitionProvider),
    )

  val diagnostics: Diagnostics = new Diagnostics(
    buffers,
    languageClient,
    clientConfig.initialConfig.statistics,
    Option(folder),
    scalaVersionSelector,
    buildTargets,
    downstreamTargets,
    initialServerConfig,
    () => userConfig,
    clientConfig,
  )

  protected def semanticdbs: Semanticdbs

  protected val connectionBspStatus =
    new ConnectionBspStatus(
      bspStatus,
      folder,
      clientConfig.icons(),
      syncStatusReporter.statusChange,
    )
  protected val bspErrorHandler: BspErrorHandler =
    new BspErrorHandler(
      () => bspSession,
      tables,
      connectionBspStatus,
    )

  /**
   * When `.metals/mbt.json` changes and the active BSP connection is the
   * built-in MBT server, subclasses reconnect so imported build metadata
   * refreshes.
   */
  protected def reconnectAfterMbtJsonChange(): Future[Unit] =
    Future.successful(())

  private def sourceJarTimes(build: MbtBuild): Map[String, Option[Long]] =
    build.getUncheckedSources.asScala
      .filter(_.endsWith(".srcjar"))
      .map { source =>
        val modified =
          Try(Files.getLastModifiedTime(folder.resolve(source).toNIO).toMillis)
        source -> modified.toOption
      }
      .toMap

  private val reloadMbtJson = BatchedFunction.fromFuture[Unit, Unit](
    _ =>
      Future {
        val updated = MbtBuild.load(mbtJsonPath.toNIO, Some(mbtSnapshot))
        val updatedSourceJarTimes = sourceJarTimes(updated.build)
        if (
          !updated.build.isEmpty &&
          (updated eq mbtSnapshot) &&
          updatedSourceJarTimes == mbtSourceJarTimes &&
          updatedSourceJarTimes.forall { case (source, modifiedTime) =>
            modifiedTime.forall { time =>
              GitVCS.isSrcJarExtracted(folder.resolve(source), folder, time)
            }
          }
        )
          false
        else {
          mbtSnapshot = updated
          mbtSourceJarTimes = updatedSourceJarTimes
          compilers.clearFallbackCompilerCache()
          true
        }
      }.flatMap { changed =>
        if (changed) reconnectAfterMbtJsonChange()
        else Future.unit
      }.andThen { case Failure(_) =>
        mbtSnapshot = mbtSnapshot.copy(digest = None)
      },
    "reloadMbtJson",
  )

  private val sleeper: Sleeper =
    new Sleeper.ScheduledExecutorServiceSleeper(sh)

  protected val mbt2 = new MbtWorkspaceSymbolProvider(
    workspace = folder,
    userConfig = () => userConfig,
    buffers = buffers,
    time = time,
    metrics = metrics,
    mtags = () => mtags,
    progress = workDoneProgress,
    onIndexingDone = restartFallbackCompilers,
    fallbackClasspaths = () => compilers.fallbackClasspaths,
    sleeper = sleeper,
    indexFilters = MbtIndexFilter.allFilters,
    metalsOutDir = Some(embedded.targetDir),
    mbtBuild = () => mbtBuild,
  )

  override val mbtSymbolSearch: MbtWorkspaceSymbolProvider = mbt2
  val workspaceSymbols: WorkspaceSymbolProvider =
    new WorkspaceSymbolProvider(
      folder,
      buildTargets,
      definitionIndex,
      saveClassFileToDisk = !clientConfig.isVirtualDocumentSupported(),
      userConfig = () => userConfig,
      excludedPackageHandler = () => excludedPackageHandler,
      classpathSearchIndexer = classpathSearchIndexer,
      mbtWorkspaceSymbolProvider = mbtSymbolSearch,
      mtags = () => mtags,
    )

  protected def warnings: Warnings = NoopWarnings

  protected val definitionProvider: DefinitionProvider = new DefinitionProvider(
    folder,
    () => mtags,
    buffers,
    definitionIndex,
    () => semanticdbs,
    () => compilers,
    trees,
    buildTargets,
    scalaVersionSelector,
    saveDefFileToDisk = !clientConfig.isVirtualDocumentSupported(),
    sourceMapper,
    () => userConfig,
    mbt2,
  )

  val stacktraceAnalyzer: StacktraceAnalyzer = new StacktraceAnalyzer(
    folder,
    buffers,
    definitionProvider,
    clientConfig.icons(),
    clientConfig.commandInHtmlFormat(),
  )

  protected val testProvider: TestSuitesProvider = new TestSuitesProvider(
    buildTargets,
    buildTargetClasses,
    trees,
    definitionIndex,
    () => semanticdbs,
    buffers,
    clientConfig,
    () => userConfig,
    languageClient,
    getVisibleName,
    folder,
    workDoneProgress,
    () => mbtReferenceProvider,
  )

  protected lazy val codeLensProvider: CodeLensProvider = {
    val runTestLensProvider =
      new RunTestCodeLens(
        buildTargetClasses,
        buffers,
        scalaVersionSelector,
        buildTargets,
        clientConfig,
        () => userConfig,
        folder,
        diagnostics,
      )
    val goSuperLensProvider = new SuperMethodCodeLens(
      buffers,
      () => userConfig,
      scalaVersionSelector,
      clientConfig,
    )
    val worksheetCodeLens = new WorksheetCodeLens(clientConfig)
    val gotoTestLensProvider = new GotoTestCodeLens(
      buffers,
      () => userConfig,
      gotoTestProvider,
      scalaVersionSelector,
    )

    new CodeLensProvider(
      codeLensProviders = List(
        runTestLensProvider,
        goSuperLensProvider,
        worksheetCodeLens,
        testProvider,
        gotoTestLensProvider,
      ),
      () => semanticdbs,
      stacktraceAnalyzer,
    )
  }

  protected val formattingProvider: FormattingProvider = new FormattingProvider(
    folder,
    buffers,
    () => userConfig,
    languageClient,
    clientConfig,
    statusBar,
    workDoneProgress,
    clientConfig.icons(),
    tables,
    buildTargets,
  )
  protected val onTypeFormattingProvider =
    new OnTypeFormattingProvider(buffers, trees, () => userConfig)
  protected val rangeFormattingProvider =
    new RangeFormattingProvider(
      buffers,
      trees,
      () => userConfig,
      formattingProvider,
      scalaVersionSelector,
    )

  protected def onCreate(path: AbsolutePath): Future[Unit] = {
    buildTargets.onCreate(path)
    compilers.didChange(path)
  }

  protected val interactiveSemanticdbs: InteractiveSemanticdbs = {
    register(
      new InteractiveSemanticdbs(
        folder,
        buildTargets,
        charset,
        tables,
        () => compilers,
        () => semanticDBIndexer,
        buffers,
        scalaCli,
        featureFlags,
      )
    )
  }

  protected val symbolSearch: MetalsSymbolSearch = new MetalsSymbolSearch(
    symbolDocs,
    workspaceSymbols,
    definitionProvider,
    mbt2,
    () => userConfig,
    () => mtags,
  )

  val gotoTestProvider: GotoTestProvider = new GotoTestProvider(
    () => semanticdbs,
    symbolSearch,
    workspaceSymbols,
    languageClient,
  )

  val worksheetProvider: WorksheetProvider = register(
    new WorksheetProvider(
      folder,
      buffers,
      buildTargets,
      languageClient,
      () => userConfig,
      workDoneProgress,
      diagnostics,
      embedded,
      compilations,
      scalaVersionSelector,
      clientConfig,
    )
  )

  val compilers: Compilers = register(
    new Compilers(
      folder,
      clientConfig,
      initialServerConfig,
      () => userConfig,
      buildTargets,
      buffers,
      diagnostics,
      symbolSearch,
      embedded,
      workDoneProgress,
      sh,
      time,
      initializeParams,
      () => excludedPackageHandler,
      scalaVersionSelector,
      trees,
      () => mtags,
      mtagsResolver,
      sourceMapper,
      worksheetProvider,
      () => referencesProvider,
      mbt2,
      mbt2,
      workDoneProgress,
      timerProvider,
      metrics,
      featureFlags,
      () => mbtBuild,
      mbt2,
    )
  )

  if (initialServerConfig.telemetry.isMetricsEnabled)
    register(
      new MemoryMonitoring(
        initialServerConfig,
        metrics,
        () => compilers.loadedPresentationCompilerCount(),
        folder.filename.toString,
        sh,
      )
    )

  val mbtReferenceProvider = new MbtReferenceProvider(
    mbtSymbolSearch,
    compilers,
    buffers,
    () => semanticdbs,
    buildTargets,
    time,
    languageClient,
    workDoneProgress,
    metrics,
    folder,
    () => userConfig,
  )

  val referencesProvider: ReferenceProvider = new ReferenceProvider(
    folder,
    () => semanticdbs,
    buffers,
    definitionProvider,
    trees,
    buildTargets,
    compilers,
    scalaVersionSelector,
  )

  protected val packageProvider: PackageProvider =
    new PackageProvider(
      buildTargets,
      trees,
      referencesProvider,
      buffers,
      definitionProvider,
      () => mtags,
    )

  protected val newFileProvider: NewFileProvider = new NewFileProvider(
    languageClient,
    packageProvider,
    scalaVersionSelector,
    clientConfig.icons(),
    clientConfig.isReadClipboardProvider(),
    buildTargets,
    trees,
    onCreate = path => {
      for {
        _ <- onCreate(path)
        _ <- onChange(List(path))
      } yield ()
    },
  )

  protected val javaFormattingProvider: JavaFormattingProvider =
    new JavaFormattingProvider(
      buffers,
      () => userConfig,
      buildTargets,
      () => languageClient,
    )

  val implementationProvider: ImplementationProvider =
    new ImplementationProvider(
      () => semanticdbs,
      folder,
      buffers,
      definitionProvider,
      scalaVersionSelector,
      compilers,
      buildTargets,
      () => mtags,
    )

  protected val symbolHierarchyOps: SymbolHierarchyOps =
    new SymbolHierarchyOps(
      folder,
      buildTargets,
      () => semanticdbs,
      definitionIndex,
      scalaVersionSelector,
      buffers,
      () => mtags,
    )

  protected val supermethods: Supermethods = new Supermethods(
    languageClient,
    definitionProvider,
    symbolHierarchyOps,
    mbtSymbolSearch,
    () => userConfig,
    compilers,
  )

  protected val scalafixProvider: ScalafixProvider = ScalafixProvider(
    buffers,
    () => userConfig,
    folder,
    workDoneProgress,
    compilations,
    languageClient,
    buildTargets,
    interactiveSemanticdbs,
    tables,
    buildHasErrors,
    diagnostics,
    statusBar,
  )

  val semanticDBIndexer: SemanticdbIndexer = new SemanticdbIndexer(
    List(
      referencesProvider,
      implementationProvider,
      testProvider,
      buildTargetClasses,
      scalafixProvider,
    ),
    buildTargets,
    folder,
  )

  protected val callHierarchyProvider: CallHierarchyProvider =
    new CallHierarchyProvider(
      folder,
      definitionProvider,
      clientConfig.icons(),
      () => compilers,
      trees,
      javaTrees,
      buildTargets,
      mbtReferenceProvider,
      workDoneProgress,
    )

  protected val typeHierarchyProvider: TypeHierarchyProvider =
    new TypeHierarchyProvider(
      () => semanticdbs,
      definitionProvider,
      implementationProvider,
      Some(mbtReferenceProvider),
    )

  protected val renameProvider: RenameProvider = new RenameProvider(
    mbtReferenceProvider,
    definitionProvider,
    folder,
    languageClient,
    buffers,
    compilations,
    compilers,
    clientConfig,
    trees,
  )

  def buildHasErrors(path: scala.meta.io.AbsolutePath): Boolean =
    buildClient.buildHasErrors(path)

  protected val codeActionProvider: CodeActionProvider = new CodeActionProvider(
    compilers,
    folder,
    buffers,
    buildTargets,
    scalafixProvider,
    trees,
    javaTrees,
    diagnostics,
    languageClient,
    clientConfig,
  )

  protected val inlayHintResolveProvider: InlayHintResolveProvider =
    new InlayHintResolveProvider(
      definitionProvider,
      compilers,
    )
  def optFileSystemSemanticdbs(): Option[FileSystemSemanticdbs] = None

  protected def fileDecoderProvider: FileDecoderProvider

  def loadedPresentationCompilerCount(): Int =
    compilers.loadedPresentationCompilerCount()

  def evictIdleCompilers(): Unit =
    compilers.evictIdleCompilers()

  protected val findTextInJars: FindTextInDependencyJars =
    new FindTextInDependencyJars(
      buildTargets,
      () => folder,
      languageClient,
      saveJarFileToDisk = !clientConfig.isVirtualDocumentSupported(),
    )

  protected val syncStatusReporter: SyncStatusReporter =
    new SyncStatusReporter(languageClient, buildTargets)

  private val metalsPasteProvider: MetalsPasteProvider =
    new MetalsPasteProvider(
      compilers,
      buildTargets,
      definitionProvider,
      trees,
    )

  def parseTreesAndPublishDiags(paths: Seq[AbsolutePath]): Future[Unit] = {
    Future
      .traverse(paths.distinct) { path =>
        if (path.isScalaFilename && buffers.contains(path)) {
          Future(diagnostics.onSyntaxError(path, trees.didChange(path)))
        } else if (path.isJavaFilename && buffers.contains(path)) {
          Future(diagnostics.onSyntaxError(path, javaTrees.didChange(path)))
        } else {
          Future.successful(())
        }
      }
      .ignoreValue
  }

  def register[T <: Cancelable](cancelable: T): T = {
    cancelables.add(cancelable)
    cancelable
  }

  protected def loadFingerPrints(): Future[Unit] = Future {
    // load fingerprints from last execution
    fingerprints.addAll(tables.fingerprints.load())
  }

  def allActionCommandsIds = codeActionProvider.allActionCommandsIds

  def executeCodeActionCommand(
      params: l.ExecuteCommandParams,
      token: CancelToken,
  ): Future[Unit] = codeActionProvider.executeCommands(params, token)

  protected def registerNiceToHaveFilePatterns(): Unit = {
    for {
      params <- Option(initializeParams)
      capabilities <- Option(params.getCapabilities)
      workspace <- Option(capabilities.getWorkspace)
      didChangeWatchedFiles <- Option(workspace.getDidChangeWatchedFiles)
      if didChangeWatchedFiles.getDynamicRegistration
    } yield {
      languageClient.registerCapability(
        new RegistrationParams(
          List(
            new Registration(
              "1",
              "workspace/didChangeWatchedFiles",
              clientConfig
                .globSyntax()
                .registrationOptions(
                  this.folder
                ),
            )
          ).asJava
        )
      )
    }
  }

  protected def onInitialized(): Future[Unit]

  def initialized(): Future[Unit] =
    if (wasInitialized.compareAndSet(false, true)) {
      registerNiceToHaveFilePatterns()

      for {
        _ <- loadFingerPrints()
        _ <-
          Future
            .sequence(
              List[Future[Unit]](
                onInitialized(),
                Future {
                  mbtSymbolSearch.onReindex()
                }.flatMap { stats =>
                  if (Testing.isEnabled) {
                    stats.backgroundJobs
                  } else {
                    Future.unit
                  }
                },
                Future(workspaceSymbols.indexClasspath()),
                Future(formattingProvider.load()),
              )
            )
      } yield {}
    } else Future.unit

  def onShutdown(): Unit = {
    tables.fingerprints.save(fingerprints.getAllFingerprints().filter {
      (path, _) => path.isScalaOrJava && !isDependencySource(path)
    })
    cancel()
  }

  def setUserConfig(newConfig: UserConfiguration): UserConfiguration = {
    val old = userConfig
    userConfig = newConfig
    excludedPackageHandler = ExcludedPackagesHandler.fromUserConfiguration(
      userConfig.excludedPackages.getOrElse(Nil)
    )
    userConfigPromise.trySuccess(())
    old
  }

  def onUserConfigUpdate(newConfig: UserConfiguration): Future[Unit] = {
    val old = setUserConfig(newConfig)

    if (old.workspaceSymbolProvider != newConfig.workspaceSymbolProvider) {
      Future(mbtSymbolSearch.onReindex())
    }

    if (
      newConfig.javaSymbolLoader.isTurbineClasspath &&
      old.javaSymbolLoader != newConfig.javaSymbolLoader
    ) {
      Future {
        mbt2.recompileTurbineClasspath()
      }
    }

    if (userConfig.excludedPackages != old.excludedPackages) {
      workspaceSymbols.indexClasspath()
    }

    if (userConfig.fallbackScalaVersion != old.fallbackScalaVersion) {
      compilers.restartFallbackCompilers()
    }

    if (
      userConfig.symbolPrefixes != old.symbolPrefixes ||
      userConfig.shimGlobs != old.shimGlobs ||
      userConfig.javaHome != old.javaHome
    ) {
      compilers.restartAll()
    }
    Future.unit
  }

  override def didOpen(
      params: DidOpenTextDocumentParams
  ): CompletableFuture[Unit] = {
    val path = params.getTextDocument.getUri.toAbsolutePath
    // In some cases like peeking definition didOpen might be followed up by close
    // and we would lose the notion of the focused document
    recentlyOpenedFiles.add(path)
    focusedDocumentBuildTarget.set(
      buildTargets.inverseSources(path).getOrElse(null)
    )
    val buildTargetClassesReady = buildTargets
      .inverseSources(path)
      .flatMap(buildTargets.activatePlatformForTarget)
      .map { platform =>
        buildTargetClasses.rebuildIndex(
          buildTargets.targetsByPlatform(platform)
        )
      }
      .getOrElse(Future.unit)

    // Update md5 fingerprint from file contents on disk
    fingerprints.add(path, FileIO.slurp(path, charset))
    // Update in-memory buffer contents from LSP client
    buffers.put(
      path,
      params.getTextDocument.getText,
      params.getTextDocument.getVersion(),
    )

    val optVersion =
      Option.when(initializeParams.supportsVersionedWorkspaceEdits)(
        params.getTextDocument().getVersion()
      )

    packageProvider
      .workspaceEdit(path, params.getTextDocument().getText(), optVersion)
      .map(new ApplyWorkspaceEditParams(_))
      .foreach(languageClient.applyEdit)

    val parser = parseTrees(path)
    if (isDependencySource(path)) {
      Future
        .sequence(
          List(parser)
        )
        .ignoreValue
        .asJava
    } else {
      buildServerPromise.future.flatMap { _ =>
        def load(): Future[Unit] = {
          Future
            .sequence(
              List(
                compileFileAndRestartIfFirst(
                  path,
                  assumeDidNotChange = true,
                ),
                compilers.load(List(path)),
                parser,
                buildTargetClassesReady.flatMap(_ => testProvider.didOpen(path)),
              )
            )
            .ignoreValue
        }
        initialBuildTargetsReadyForDiagnostics.flatMap(_ =>
          maybeImportFileAndLoad(path, load)
        )
      }.asJava
    }
  }

  def maybeImportFileAndLoad(
      path: AbsolutePath,
      load: () => Future[Unit],
  ): Future[Unit]

  /**
   * Corresponds to LSP `didFocus` event.
   */
  def didFocus(
      uri: String
  ): CompletableFuture[DidFocusResult] = {
    val path = uri.toAbsolutePath
    val prevBuildTarget = focusedDocumentBuildTarget.getAndUpdate { current =>
      buildTargets
        .inverseSources(path)
        .getOrElse(current)
    }
    scalaCli.didFocus(path)
    syncStatusReporter.didFocus(uri)

    val future =
      if (isDependencySource(path)) {
        diagnostics.publishDiagnosticsNotAdjusted(path, Nil)
        Future.successful(DidFocusResult.NoBuildTarget)
      } else {
        for {
          _ <- initialBuildTargetsReadyForDiagnostics
          // Publishes unless a newer diagnostic request cancelled this one.
          _ <- compilers.didFocus(path)
          result <-
            if (recentlyOpenedFiles.isRecentlyActive(path)) {
              Future.successful(DidFocusResult.RecentlyActive)
            } else {
              maybeCompileOnDidFocus(path, prevBuildTarget)
            }
        } yield result
      }

    future.asJava
  }

  private def isDependencySource(path: AbsolutePath): Boolean =
    path.isDependencySource(folder) ||
      buildTargets.isDependencySource(path) ||
      buildTargets.checkIfGeneratedSource(path.toNIO)

  private def initialBuildTargetsReadyForDiagnostics: Future[Unit] =
    if (
      userConfig.workspaceSymbolProvider.isMBT &&
      userConfig.javaSymbolLoader.isTurbineClasspath
    ) {
      buildServerPromise.future.flatMap { _ =>
        if (bspSession.isDefined) initialBuildTargetsReady.future
        else Future.unit
      }
    } else Future.unit

  def sync(
      uri: String,
      mode: String,
  ): Future[Unit] = {
    syncStatusReporter.onSync(uri, mode)
    val path = uri.toAbsolutePath
    buildTargets.bspSync(path, mode) match {
      case Some(syncFuture) =>
        syncFuture
          .map(result =>
            onBuildTargetChanges(
              new b.DidChangeBuildTarget(result.getChanges)
            )
          )
          .andThen { case _ => syncStatusReporter.importFinished(Some(uri)) }
      case None =>
        // TODO(apatti): fallback to using inverse sources, clean up once fully migrated
        buildTargets
          .bspInverseSources(path)
          .andThen { case _ => syncStatusReporter.importFinished(Some(uri)) }
          .ignoreValue
    }
  }

  protected def maybeCompileOnDidFocus(
      path: AbsolutePath,
      prevBuildTarget: b.BuildTargetIdentifier,
  ): Future[DidFocusResult] = {
    userConfigPromise.future.flatMap { _ =>
      focusedDocumentBuildTarget.set(
        buildTargets.inverseSources(path).getOrElse(null)
      )
      buildTargets
        .inverseSources(path)
        .flatMap(buildTargets.activatePlatformForTarget)
        .foreach { platform =>
          buildTargetClasses.rebuildIndex(
            buildTargets.targetsByPlatform(platform)
          )
        }
      buildTargets.inverseSources(path) match {
        case Some(target)
            if userConfig.buildOnFocus && prevBuildTarget != target =>
          compileFileAndRestartIfFirst(path)
            .map(_ => DidFocusResult.Compiled)
        case _ if userConfig.buildOnFocus && path.isWorksheet =>
          compilations
            .compileFile(path)
            .map(_ => DidFocusResult.Compiled)
        case Some(_) =>
          Future.successful(DidFocusResult.Compiled)
        case None =>
          Future.successful(DidFocusResult.NoBuildTarget)
      }
    }
  }

  /**
   * Compile the file and, if its target was not compiled before on the current
   * build server connection, restart the presentation compiler. The build server
   * (e.g. Bloop) might populate the classes directory of a new connection during
   * that compilation without sending `build/taskFinish` if it's a no-op, so the
   * presentation compiler created in the meantime wouldn't see the classes.
   */
  private def compileFileAndRestartIfFirst(
      path: AbsolutePath,
      assumeDidNotChange: Boolean = false,
  ): Future[b.CompileResult] = {
    val firstCompile = buildTargets
      .inverseSources(path)
      .filterNot(compilations.wasCompiledOnCurrentConnection)
    compilations
      .compileFile(path, assumeDidNotChange = assumeDidNotChange)
      .flatMap { result =>
        firstCompile match {
          case Some(target) if result.getStatusCode == b.StatusCode.OK =>
            compilers.restartPresentationCompilers(target)
            compilers.didFocus(path).map(_ => result)
          case _ => Future.successful(result)
        }
      }
  }

  override def didChange(
      params: DidChangeTextDocumentParams
  ): CompletableFuture[Unit] = {
    val changesSize = params.getContentChanges.size()
    if (changesSize != 1) {
      scribe.debug(
        s"did change notification contained $changesSize content changes, expected 1"
      )
    }

    params.getContentChanges.asScala.lastOption match {
      case None => CompletableFuture.completedFuture(())
      case Some(change) =>
        val path = params.getTextDocument.getUri.toAbsolutePath
        Option(params.getTextDocument.getVersion()) match {
          case Some(version) => buffers.put(path, change.getText, version)
          case None => buffers.put(path, change.getText)
        }
        diagnostics.didChange(path)
        val futures = List.newBuilder[Future[Unit]]
        futures += compilers.didChange(path)
        futures += referencesProvider.didChange(path, change.getText)
        futures += parseTrees(path)
        Future.sequence(futures.result()).ignoreValue.asJava
    }
  }

  override def didClose(params: DidCloseTextDocumentParams): Unit = {
    val path = params.getTextDocument.getUri.toAbsolutePath
    buffers.remove(path)
    compilers.didClose(path)
    trees.didClose(path)
    javaTrees.didClose(path)
    diagnostics.onClose(path)
    interactiveSemanticdbs.onClose(path)
  }

  override def didSave(
      params: DidSaveTextDocumentParams
  ): CompletableFuture[Unit] = {
    val path = params.getTextDocument.getUri.toAbsolutePath
    savedFiles.add(path)
    mbt2.didSave(path)
    // The Java presentation compiler caches resolved symbols from the
    // synthesized proto outline and won't re-request them until restarted.
    if (path.isProtoFilename) {
      compilers.restartJavaCompilers()
    }
    Future
      .sequence(
        List(
          Future.successful(
            buildTargets
              .inverseSources(path)
              .foreach(compilers.restartPresentationCompilers)
          ),
          refreshAllDiagnostics(),
          renameProvider.runSave(),
          parseTrees(path),
          onChange(List(path)),
        )
      )
      .ignoreValue
      .asJava
  }

  private def refreshAllDiagnostics(): Future[Unit] = {
    refreshDiagnostics(_ => true)
  }
  protected def refreshDiagnostics(
      isIncludedPath: AbsolutePath => Boolean
  ): Future[Unit] = {
    // rerun diagnostics for all open documents
    val futures =
      buffers.open.filter(isIncludedPath).map { path =>
        compilers.didFocus(path).ignoreValue
      }
    Future.sequence(futures).map(_ => ())
  }

  def resetPresentationCompilers(): Future[Unit] = {
    compilers.restartAll()
    refreshDiagnostics(path => buildTargets.inverseSources(path).isDefined)
  }

  def restartFallbackCompilers(): Future[Unit] = {
    compilers.restartFallbackCompilers()
    initialBuildTargetsReadyForDiagnostics.flatMap(_ =>
      refreshDiagnostics(path => buildTargets.inverseSources(path).isEmpty)
    )
  }

  protected def didCompileTarget(report: CompileReport): Unit = {
    compilers.didCompile(report)
    focusedDocument.foreach(doc => didFocus(doc.toURI.toString))
  }

  def didChangeWatchedFiles(
      events: List[FileEvent]
  ): Future[Unit] = {
    val importantEvents =
      events
        .filterNot(event =>
          event.getUri().toAbsolutePathSafe match {
            case None => true
            case Some(path) =>
              savedFiles.isRecentlyActive(path) || path.isDirectory
          }
        ) // de-duplicate didSave events.
        .toSeq
    val (deleteEvents, changeAndCreateEvents) =
      importantEvents.partition(_.getType().equals(FileChangeType.Deleted))
    val (bloopReportDelete, otherDeleteEvents) =
      deleteEvents.partition(
        _.getUri().toAbsolutePath.toNIO
          .startsWith(reports.bloop.maybeReportsDir)
      )
    if (bloopReportDelete.nonEmpty) connectionBspStatus.onReportsUpdate()

    val futures = List.newBuilder[Future[Unit]]
    val deletions =
      otherDeleteEvents.map(event => onDelete(event.getUri().toAbsolutePath))
    futures ++= deletions
    // A deleted .proto takes the types its outlines compiled to off CLASS_PATH,
    // but the Java presentation compiler keeps the symbols it already resolved
    // from those outlines and does not ask again until it restarts. The restart
    // waits for the deletions, since one before them reads the outlines back.
    if (otherDeleteEvents.exists(_.getUri().toAbsolutePath.isProtoFilename)) {
      futures += Future
        .sequence(deletions)
        .flatMap { _ =>
          compilers.restartJavaCompilers()
          // A restarted compiler reports what the proto declares now only
          // once it runs again, so run it rather than wait for the next edit.
          refreshDiagnostics(_.isJavaFilename)
        }
    }
    val paths = changeAndCreateEvents.map(_.getUri().toAbsolutePath)
    if (paths.contains(mbtJsonPath)) futures += reloadMbtJson(())
    // A proto file can change on disk without ever going through didSave,
    // for example when a rename's workspace edit is applied to a file that
    // isn't open in an editor. Without this, the synthesized outline and
    // the Java presentation compiler's cached symbols go stale until the
    // next full restart.
    if (paths.exists(_.isProtoFilename)) {
      paths.filter(_.isProtoFilename).foreach(mbt2.didSave)
      compilers.restartJavaCompilers()
      futures += refreshDiagnostics(_.isJavaFilename)
    }
    futures += onChange(paths)
    Future.sequence(futures.result()).ignoreValue
  }

  /**
   * This filter is an optimization and it is closely related to which files are
   * processed in [[didChangeWatchedFiles]]
   */
  protected def fileWatchFilter(path: Path): Boolean = {
    val abs = AbsolutePath(path)
    abs.isScalaOrJava || abs.isProtoFilename || abs.isSemanticdb ||
    abs.isInBspDirectory(folder)
  }

  protected def onChange(paths: Seq[AbsolutePath]): Future[Unit] = {
    val pathsWithFingerPrints =
      paths.map { path =>
        val fingerprint = fingerprints.add(path, FileIO.slurp(path, charset))
        (path, fingerprint)
      }
    Future
      .sequence(
        List(
          Future(indexer.reindexWorkspaceSources(paths).job).flatten,

          // under testing, this future is never completed. instead of hanging,
          // proceed by compiling on save, as is the default in the upstream OSS project
          if (Testing.isEnabled && !userConfigPromise.isCompleted)
            compilations
              .compileFiles(pathsWithFingerPrints)
          else
            userConfigPromise.future
              .flatMap { _ =>
                if (userConfig.buildOnChange)
                  compilations
                    .compileFiles(pathsWithFingerPrints)
                else Future.successful(())
              },
        ) ++ paths.map(f => Future(interactiveSemanticdbs.textDocument(f)))
      )
      .ignoreValue
  }

  protected def onDelete(path: AbsolutePath): Future[Unit] = {
    Future
      .sequence(
        List(
          // See comments above about hanging tests. Same issue here.
          if (Testing.isEnabled && !userConfigPromise.isCompleted)
            compilations.compileFiles(List((path, Fingerprint.empty)))
          else
            userConfigPromise.future.flatMap { _ =>
              if (userConfig.buildOnChange)
                compilations
                  .compileFiles(List((path, Fingerprint.empty)))
              else Future.successful(())
            },
          Future {
            diagnostics.didDelete(path)
            testProvider.onFileDelete(path)
            mbtSymbolSearch.onDidDelete(path)
          }.flatten,
        )
      )
      .ignoreValue
  }

  override def definition(
      params: TextDocumentPositionParams
  ): CompletableFuture[util.List[Location]] =
    CancelTokens.future { token =>
      val result = definitionResult(params, token)
      result.map(_.locations)
    }

  override def declaration(
      position: TextDocumentPositionParams
  ): CompletableFuture[util.List[Location]] =
    CancelTokens.future { token =>
      compilers.declaration(position, token).map(_.locations)
    }

  override def typeDefinition(
      position: TextDocumentPositionParams
  ): CompletableFuture[util.List[Location]] =
    CancelTokens.future { token =>
      compilers.typeDefinition(position, token).map { result =>
        // Check if any location points to a proto-java virtual file
        val hasProtoJavaLocation = result.locations.asScala.exists { loc =>
          mbt.ProtoJavaVirtualFile.isProtoJavaUri(loc.getUri())
        }
        if (hasProtoJavaLocation) {
          // Redirect to proto service/message definition
          val protoLocations = result.locations.asScala.flatMap { loc =>
            if (mbt.ProtoJavaVirtualFile.isProtoJavaUri(loc.getUri())) {
              // Extract proto path and find the service/message definition
              mbt.ProtoJavaVirtualFile.extractProtoPath(loc.getUri()).flatMap {
                protoPath =>
                  findProtoTypeDefinition(protoPath, result.symbol)
              }
            } else {
              Some(loc)
            }
          }
          protoLocations.asJava
        } else {
          result.locations
        }
      }
    }

  /**
   * Finds the proto type definition for a proto-generated Java class.
   *
   * Maps the Java class symbol to the corresponding proto message/service definition.
   */
  private def findProtoTypeDefinition(
      protoPath: AbsolutePath,
      javaSymbol: String,
  ): Option[Location] = {
    import scala.meta.internal.mtags.proto.ProtoMtagsV2
    import scala.util.control.NonFatal

    try {
      val sym = Symbol(javaSymbol)
      // For gRPC stub classes, extract the service name
      // e.g., "com/example/GreeterGrpc$GreeterBlockingStub#" -> "Greeter"
      val className = sym.displayName
      val serviceName = className
        .stripSuffix("ImplBase")
        .stripSuffix("BlockingStub")
        .stripSuffix("FutureStub")
        .stripSuffix("Stub")
        .stripSuffix("Grpc")

      val input = protoPath.toInputFromBuffers(buffers)
      val protoMtags = new ProtoMtagsV2(input, includeMembers = false)
      val doc = protoMtags.index()

      // First try to find a service with this name
      val serviceOcc = doc.occurrences.find { occ =>
        occ.symbol.endsWith(s"$serviceName#") &&
        occ.role == scala.meta.internal.semanticdb.SymbolOccurrence.Role.DEFINITION &&
        doc.symbols.exists { info =>
          info.symbol == occ.symbol && info.kind.isInterface
        }
      }

      // If not a service, try to find a message with this name
      val messageOcc = serviceOcc.orElse {
        doc.occurrences.find { occ =>
          occ.symbol.endsWith(s"$className#") &&
          occ.role == scala.meta.internal.semanticdb.SymbolOccurrence.Role.DEFINITION
        }
      }

      messageOcc.flatMap { occ =>
        occ.range.map { range =>
          new Location(protoPath.toURI.toString(), range.toLsp)
        }
      }
    } catch {
      case NonFatal(e) =>
        scribe.debug(s"Failed to find proto type definition for $javaSymbol", e)
        None
    }
  }

  override def implementation(
      position: TextDocumentPositionParams
  ): CompletableFuture[util.List[Location]] =
    CancelTokens.future { _ =>
      if (userConfig.referenceProvider.isMbt) {
        mbtReferenceProvider.implementations(position).map { result =>
          notifyIncompleteSearch(
            result.isIncomplete,
            result.processedCandidates,
            result.totalCandidates,
            "Implementations",
          )
          result.results.asJava
        }
      } else {
        implementationProvider.implementations(position).map(_.asJava)
      }
    }

  override def hover(params: HoverExtParams): CompletableFuture[Hover] = {
    CancelTokens.future { token =>
      compilers
        .hover(params, token)
        .map(_.map(_.toLsp()).orNull)
    }
  }

  def inlayHints(
      params: InlayHintParams
  ): CompletableFuture[util.List[InlayHint]] = {
    CancelTokens.future { token =>
      for {
        _ <- userConfigPromise.future
        hints <-
          if (userConfig.areSyntheticsEnabled())
            compilers.inlayHints(params, token)
          else Future.successful(List.empty[l.InlayHint].asJava)
        worksheet <- worksheetProvider.inlayHints(
          params.getTextDocument().getUri().toAbsolutePathSafe,
          token,
        )
      } yield (hints.asScala ++ worksheet).asJava
    }
  }

  def inlayHintResolve(
      inlayHint: InlayHint
  ): CompletableFuture[InlayHint] =
    CancelTokens.future { token =>
      inlayHintResolveProvider.resolve(inlayHint, token)
    }

  def inlineValue(
      params: InlineValueParams
  ): CompletableFuture[util.List[InlineValue]] =
    CancelTokens.future { token =>
      compilers.inlineValues(params, token)
    }

  override def documentHighlights(
      params: TextDocumentPositionParams
  ): CompletableFuture[util.List[DocumentHighlight]] =
    CancelTokens.future { token =>
      compilers.documentHighlight(params, token)
    }

  override def documentLink(
      params: DocumentLinkParams
  ): CompletableFuture[util.List[DocumentLink]] = {
    CancelTokens { _ =>
      documentLinksProvider.getLinks(
        params.getTextDocument().getUri().toAbsolutePath
      )
    }
  }

  override def documentLinkResolve(
      params: DocumentLink
  ): CompletableFuture[DocumentLink] = {
    CancelTokens { _ =>
      documentLinksProvider.resolve(params)
    }
  }

  override def documentSymbol(
      params: DocumentSymbolParams
  ): CompletableFuture[
    JEither[util.List[DocumentSymbol], util.List[SymbolInformation]]
  ] =
    CancelTokens { _ =>
      documentSymbolProvider
        .documentSymbols(params.getTextDocument().getUri().toAbsolutePath)
        .asJava
    }

  protected def optProjectRoot: Option[AbsolutePath] = None

  override def formatting(
      params: DocumentFormattingParams
  ): CompletableFuture[util.List[TextEdit]] =
    CancelTokens.future { token =>
      val path = params.getTextDocument.getUri.toAbsolutePath
      if (path.isJava)
        javaFormattingProvider.format(params)
      else {
        val projectRoot = optProjectRoot.getOrElse(folder)
        formattingProvider.format(path, projectRoot, token)
      }
    }

  override def onTypeFormatting(
      params: DocumentOnTypeFormattingParams
  ): CompletableFuture[util.List[TextEdit]] =
    CancelTokens.future { _ =>
      parseTrees
        .currentFuture()
        .map { _ =>
          val path = params.getTextDocument.getUri.toAbsolutePath
          if (path.isJava)
            javaFormattingProvider.format()
          else
            onTypeFormattingProvider.format(params).asJava
        }
    }

  override def rangeFormatting(
      params: DocumentRangeFormattingParams
  ): CompletableFuture[util.List[TextEdit]] =
    CancelTokens.future { token =>
      parseTrees
        .currentFuture()
        .map { _ =>
          val path = params.getTextDocument.getUri.toAbsolutePath
          if (path.isJava)
            javaFormattingProvider.formatRange(params)
          else {
            val projectRoot = optProjectRoot.getOrElse(folder)
            rangeFormattingProvider.format(params, projectRoot, token).asJava
          }
        }
    }

  override def prepareRename(
      params: TextDocumentPositionParams
  ): CompletableFuture[l.Range] =
    CancelTokens.future { token =>
      renameProvider.prepareRename(params, token).map(_.orNull)
    }

  override def rename(
      params: RenameParams
  ): CompletableFuture[WorkspaceEdit] =
    CancelTokens.future { token =>
      renameProvider.rename(params, token)
    }

  override def references(
      params: ReferenceParams
  ): CompletableFuture[util.List[Location]] =
    CancelTokens.future { _ =>
      if (userConfig.referenceProvider.isMbt) {
        mbtReferenceProvider.references(params).map { results =>
          results.find(_.isIncomplete).foreach { result =>
            notifyIncompleteSearch(
              result.isIncomplete,
              result.processedCandidates,
              result.totalCandidates,
              "References",
            )
          }
          getSortedLocations(results)
        }
      } else {
        referencesProvider.references(params).map(getSortedLocations)
      }
    }

  private def notifyIncompleteSearch(
      isIncomplete: Boolean,
      processed: Int,
      total: Int,
      kind: String,
  ): Unit = {
    if (isIncomplete) {
      statusBar.addMessage(
        Messages.ReferencesTimedOut.status(
          clientConfig.icons(),
          processed,
          total,
          kind,
        )
      )
      languageClient.logMessage(
        Messages.ReferencesTimedOut.logMessage(processed, total, kind)
      )
    }
  }

  private def getSortedLocations(referencesResult: List[ReferencesResult]) =
    referencesResult
      .flatMap(_.locations)
      .groupBy(_.getUri())
      .flatMap { (_, locs) =>
        locs.sortWith(sortByLocationPosition).distinct
      }
      .toSeq
      .asJava

  private def sortByLocationPosition(l1: Location, l2: Location): Boolean = {
    l1.getRange.getStart.getLine < l2.getRange.getStart.getLine
  }

  def referencesResult(
      params: ReferenceParams
  ): Future[List[ReferencesResult]] = {
    val timer = new Timer(time)
    referencesProvider.references(params).map { results =>
      if (clientConfig.initialConfig.statistics.isReferences) {
        if (results.forall(_.symbol.isEmpty)) {
          scribe.info(s"time: found 0 references in $timer")
        } else {
          scribe.info(
            s"time: found ${results.flatMap(_.locations).length} references to symbol '${results
                .map(_.symbol)
                .mkString("and")}' in $timer"
          )
        }
      }
      results
    }
  }

  override def semanticTokensFull(
      params: SemanticTokensParams
  ): CompletableFuture[SemanticTokens] = {
    CancelTokens.future { token =>
      for {
        _ <- userConfigPromise.future
        res <- compilers.semanticTokens(params, token).map { semanticTokens =>
          if (semanticTokens.getData().isEmpty()) null
          else semanticTokens
        }
      } yield res
    }
  }

  override def prepareCallHierarchy(
      params: CallHierarchyPrepareParams
  ): CompletableFuture[util.List[CallHierarchyItem]] =
    CancelTokens.future { token =>
      callHierarchyProvider.prepare(params, token).map(_.asJava)
    }

  override def callHierarchyIncomingCalls(
      params: CallHierarchyIncomingCallsParams
  ): CompletableFuture[util.List[CallHierarchyIncomingCall]] =
    CancelTokens.future { token =>
      callHierarchyProvider.incomingCalls(params, token).map(_.asJava)
    }

  override def callHierarchyOutgoingCalls(
      params: CallHierarchyOutgoingCallsParams
  ): CompletableFuture[util.List[CallHierarchyOutgoingCall]] =
    CancelTokens.future { token =>
      callHierarchyProvider.outgoingCalls(params, token).map(_.asJava)
    }

  override def prepareTypeHierarchy(
      params: TypeHierarchyPrepareParams
  ): CompletableFuture[util.List[TypeHierarchyItem]] =
    CancelTokens.future { _ =>
      typeHierarchyProvider.prepare(params).map(_.asJava)
    }

  override def typeHierarchySupertypes(
      params: TypeHierarchySupertypesParams
  ): CompletableFuture[util.List[TypeHierarchyItem]] =
    CancelTokens.future { _ =>
      typeHierarchyProvider.supertypes(params).map(_.asJava)
    }

  override def typeHierarchySubtypes(
      params: TypeHierarchySubtypesParams
  ): CompletableFuture[util.List[TypeHierarchyItem]] =
    CancelTokens.future { _ =>
      typeHierarchyProvider.subtypes(params).map { result =>
        notifyIncompleteSearch(
          result.isIncomplete,
          result.processedCandidates,
          result.totalCandidates,
          "Subtypes",
        )
        result.results.asJava
      }
    }

  override def completion(
      params: CompletionParams
  ): CompletableFuture[CompletionList] =
    CancelTokens.future { token =>
      timerProvider.timed(
        "completion",
        metricName = Some("completion"),
        transformEvent =
          _.withLanguage(params.getTextDocument.getUri.toJLanguage),
      ) {
        compilers.completions(params, token)
      }
    }

  override def completionItemResolve(
      item: CompletionItem
  ): CompletableFuture[CompletionItem] =
    CancelTokens.future { _ =>
      if (clientConfig.isCompletionItemResolve()) {
        compilers.completionItemResolve(item)
      } else {
        Future.successful(item)
      }
    }

  override def signatureHelp(
      params: TextDocumentPositionParams
  ): CompletableFuture[SignatureHelp] =
    CancelTokens.future { token =>
      compilers.signatureHelp(params, token)
    }

  override def codeAction(
      params: CodeActionParams
  ): CompletableFuture[util.List[l.CodeAction]] =
    CancelTokens.future { token =>
      codeActionProvider.codeActions(params, token).map(_.asJava)
    }

  override def codeActionResolve(
      params: CodeAction
  ): CompletableFuture[CodeAction] = {
    CancelTokens.future { token =>
      codeActionProvider
        .resolveCodeAction(params, token)
        .recover(
          getOptDisplayableMessage.andThen { msg =>
            languageClient
              .showMessage(MessageType.Info, msg)
            params
          }
        )
    }
  }

  override def codeLens(
      params: CodeLensParams
  ): CompletableFuture[util.List[CodeLens]] =
    CancelTokens.future { _ =>
      buildServerPromise.future.flatMap { _ =>
        timerProvider.timedThunk(
          "code lens generation",
          thresholdMillis = 1.second.toMillis,
        ) {
          val path = params.getTextDocument.getUri.toAbsolutePath
          codeLensProvider.findLenses(path).map(_.toList.asJava)
        }
      }
    }

  override def foldingRange(
      params: FoldingRangeRequestParams
  ): CompletableFuture[util.List[FoldingRange]] = {
    CancelTokens.future { _ =>
      val path = params.getTextDocument().getUri().toAbsolutePath
      if (path.isScala)
        parseTrees
          .currentFuture()
          .map(_ => foldingRangeProvider.getRangedForScala(path))
      else
        Future {
          foldingRangeProvider.getRangedForJava(path)
        }
    }
  }

  override def selectionRange(
      params: SelectionRangeParams
  ): CompletableFuture[util.List[SelectionRange]] = {
    CancelTokens.future { token =>
      compilers.selectionRange(params, token)
    }
  }

  def workspaceSymbol(
      params: WorkspaceSymbolParams,
      token: CancelToken,
  ): Future[List[SymbolInformation]] = {
    workspaceSymbolIndexingPromise.future.map { _ =>
      val timer = new Timer(time)
      val result =
        workspaceSymbols
          .search(params.getQuery, token, focusedDocument)
          .toList
      if (clientConfig.initialConfig.statistics.isWorkspaceSymbol) {
        scribe.info(
          s"time: found ${result.length} results for query '${params.getQuery}' in $timer"
        )
      }
      result
    }
  }

  def workspaceSymbol(query: String): Seq[SymbolInformation] = {
    workspaceSymbols.search(query, focusedDocument)
  }

  def indexSources(): Future[Unit] = Future {
    indexer.indexWorkspaceSources(buildTargets.allWritableData)
  }

  def decodeFile(uri: String): Future[DecoderResponse] =
    fileDecoderProvider.decodedFileContents(uri)

  def discoverTestSuites(uri: Option[String]): Future[List[BuildTargetUpdate]] =
    testProvider.discoverTests(uri.map(_.toAbsolutePath))

  def discoverAllTestSuites(): Future[List[BuildTargetUpdate]] =
    testProvider.discoverAllTestSuites()

  def runScalafix(uri: String): Future[ApplyWorkspaceEditResponse] =
    scalafixProvider
      .runAllRules(uri.toAbsolutePath)
      .flatMap(applyEdits(uri, _))

  def runScalafixRules(
      uri: String,
      rules: List[String],
  ): Future[ApplyWorkspaceEditResponse] =
    scalafixProvider
      .runRulesOrPrompt(uri.toAbsolutePath, rules)
      .flatMap(applyEdits(uri, _))

  def didPaste(
      params: MetalsPasteParams
  ): Future[ApplyWorkspaceEditResponse] = {
    metalsPasteProvider
      .didPaste(params, EmptyCancelToken)
      .flatMap { optEdit =>
        val didPasteEdits = rangeFormattingProvider.format(
          new DocumentRangeFormattingParams(
            params.textDocument,
            new FormattingOptions(),
            params.range,
          ),
          folder,
          EmptyCancelToken,
        )
        applyEdits(
          params.textDocument.getUri(),
          optEdit ++ didPasteEdits,
        )
      }
  }

  protected def applyEdits(
      uri: String,
      edits: List[TextEdit],
  ): Future[ApplyWorkspaceEditResponse] = languageClient
    .applyEdit(
      new l.ApplyWorkspaceEditParams(
        new l.WorkspaceEdit(Map(uri -> edits.asJava).asJava)
      )
    )
    .asScala

  def chooseClass(
      uri: String,
      granurality: ClassFinderGranularity,
  ): Future[DecoderResponse] =
    fileDecoderProvider.chooseClassFromFile(
      uri.toAbsolutePath,
      granurality,
    )

  def cascadeCompile(): Future[Unit] =
    compilations.cascadeCompileFiles(buffers.open.toSeq)

  def cleanCompile(): Future[Unit] = compilations.clean(recompile = true)

  def compileTarget(target: b.BuildTargetIdentifier): Future[b.CompileResult] =
    if (buildTargets.buildServerOf(target).exists(_.isMbt))
      Future.successful(new b.CompileResult(b.StatusCode.OK))
    else
      compilations.compileTarget(target)

  def cancelCompile(): Future[Unit] = Future {
    // We keep this in here to provide a way for clients that aren't work done progress cancel providers
    // to be able to cancel a long-running worksheet evaluation by canceling compilation.
    if (focusedDocument.exists(_.isWorksheet))
      worksheetProvider.cancel()

    compilations.cancel()
    scribe.info("compilation cancelled")
  }

  def restartCompiler(): Future[Unit] = Future { compilers.restartAll() }

  def getLocationForSymbol(symbol: String): Option[Location] =
    definitionProvider
      .fromSymbol(symbol, focusedDocument)
      .asScala
      .headOption

  def gotoTest(
      textDocumentPositionParams: TextDocumentPositionParams
  ): CompletableFuture[Object] =
    gotoTestProvider.goto(textDocumentPositionParams).asJavaObject

  def gotoSupermethod(
      textDocumentPositionParams: TextDocumentPositionParams
  ): CompletableFuture[Object] =
    supermethods
      .jumpToSuperMethod(textDocumentPositionParams)
      .asJavaObject

  def superMethodHierarchy(
      textDocumentPositionParams: TextDocumentPositionParams
  ): CompletableFuture[Object] =
    supermethods
      .jumpToSelectedSuperMethod(textDocumentPositionParams)
      .asJavaObject

  def resetNotifications(): Future[Unit] = Future {
    tables.dismissedNotifications.resetAll()
  }

  def createFile(
      directoryURI: Option[String],
      name: Option[String],
      fileType: Option[String],
      isScala: Boolean,
  ): CompletableFuture[Object] =
    newFileProvider
      .handleFileCreation(directoryURI.map(new URI(_)), name, fileType, isScala)
      .asJavaObject

  def startScalaCli(path: AbsolutePath): Future[Unit] = {
    if (scalaCli.loaded(path)) Future.unit
    else scalaCli.start(path)
  }

  def stopScalaCli(): Future[Unit] = scalaCli.stop()

  def copyWorksheetOutput(
      worksheetPath: AbsolutePath
  ): CompletableFuture[Object] = {
    worksheetProvider
      .copyWorksheetOutput(worksheetPath)
      .map { output =>
        if (output.nonEmpty) {
          output
        } else {
          languageClient.showMessage(Messages.Worksheets.unableToExport)
          ()
        }
      }
      .asJavaObject
  }

  def copyFQNOfSymbol(
      params: l.TextDocumentPositionParams
  ): Future[Option[String]] = {
    Future.successful {
      val path = params.getTextDocument.getUri.toAbsolutePath
      val dialect = scalaVersionSelector.getDialect(path)
      val pos = params.getPosition
      for {
        sym <- definitionProvider
          .symbolOccurrence(path, pos)
          .map { (occ, _) =>
            occ.symbol
          }
          .orElse {
            mtags
              .index(path, dialect)
              .occurrences
              .filter(_.range.exists(_.encloses(pos)))
              .map(_.symbol)
              .headOption
          }
      } yield sym.symbolToFullyQualifiedName
    }
  }

  def analyzeStackTrace(content: String): Option[ExecuteCommandParams] =
    stacktraceAnalyzer.analyzeCommand(content)

  def resolveStacktraceLocation(stacktraceLine: String): Option[Location] =
    stacktraceAnalyzer.resolveStacktraceLocationCommand(stacktraceLine)

  def findBuildTargetByDisplayName(target: String): Option[b.BuildTarget] =
    buildTargets.findByDisplayNameOrUri(target)

  def willRenameFile(
      oldPath: AbsolutePath,
      newPath: AbsolutePath,
  ): Future[WorkspaceEdit] =
    packageProvider.willMovePath(oldPath, newPath)

  def findTextInDependencyJars(
      params: FindTextInDependencyJarsRequest
  ): Future[List[Location]] = findTextInJars.find(params)

  protected def onBuildTargetChanges(params: b.DidChangeBuildTarget): Unit

  protected def importAfterScalaCliChanges(
      servers: Iterable[ScalaCli]
  ): Iterable[Unit] =
    servers.map { server =>
      server
        .importBuild()
        .onComplete {
          case Success(()) =>
          case Failure(exception) =>
            scribe
              .error(
                s"Error re-importing for a Scala CLI build with path ${server.path}",
                exception,
              )
        }
    }

  private val terminals: HashBiMap[(String, String), String] =
    HashBiMap.create()

  def bspTaskForTerminal(terminalId: String): Option[(String, String)] = {
    terminals.synchronized {
      Option(terminals.inverse().get(terminalId))
    }
  }

  val buildClient: ForwardingMetalsBuildClient =
    new ForwardingMetalsBuildClient(
      languageClient,
      diagnostics,
      buildTargets,
      clientConfig,
      statusBar,
      time,
      didCompileTarget,
      onBuildTargetDidCompile = { target =>
        worksheetProvider.onBuildTargetDidCompile(target)
      },
      onBuildTargetDidChangeFunc = params => {
        onBuildTargetChanges(params)
      },
      bspErrorHandler,
      workDoneProgress,
      terminals,
      moduleStatus,
    )

  protected val buildTargetClassesFinder: BuildTargetClassesFinder =
    new BuildTargetClassesFinder(
      buildTargets,
      buildTargetClasses,
      definitionIndex,
    )

  protected val debugDiscovery: DebugDiscovery = new DebugDiscovery(
    buildTargetClasses,
    buildTargets,
    buildClient,
    languageClient,
    mbtReferenceProvider,
    () => userConfig,
    folder,
    buildTargetClassesFinder,
    testProvider,
  )

  protected val debugProvider: DebugProvider = register(
    new DebugProvider(
      folder,
      buildTargets,
      buildTargetClasses,
      compilations,
      languageClient,
      buildClient,
      buildTargetClassesFinder,
      stacktraceAnalyzer,
      clientConfig,
      compilers,
      statusBar,
      workDoneProgress,
      sourceMapper,
      () => userConfig,
      testProvider,
    )
  )
  buildClient.registerLogForwarder(debugProvider)

  private def afterCompilationFinished[T](
      params: DebugDiscoveryParams
  )(action: DebugDiscoveryParams => Future[T]): Future[T] = {
    val path = Option(params.path).map(_.toAbsolutePath)
    val buildTarget = path
      .flatMap(buildTargets.inverseSources(_))
      .orElse {
        Option(params.buildTarget)
          .flatMap(buildTargets.findByDisplayNameOrUri)
          .map(_.getId())
      }

    buildTarget match {
      case Some(target) =>
        val connectionOpt = buildTargets.buildServerOf(target)
        val isMbt =
          connectionOpt.exists(c => MbtBuildServer.isMbtServer(c.name))
        if (isMbt && path.exists(_.isJava) && params.runType == "testFile") {
          action(params)
        } else if (isMbt) {
          connectionOpt
            .map { connection =>
              val compileParams = new b.CompileParams(List(target).asJava)
              connection
                .compile(compileParams, timeout = None)
                .asScala
                .flatMap { result =>
                  if (result.getStatusCode == b.StatusCode.ERROR)
                    Future.failed(
                      new Exception(s"MBT compile failed for $target")
                    )
                  else if (result.getStatusCode == b.StatusCode.CANCELLED)
                    Future.failed(
                      new Exception(s"MBT compile cancelled for $target")
                    )
                  else action(params)
                }
            }
            .getOrElse(action(params))
        } else {
          compilations
            .compileTarget(target)
            .flatMap { result =>
              if (result.getStatusCode == b.StatusCode.CANCELLED)
                Future.failed(DiscoveryFailures.WorkspaceResetException)
              else action(params)
            }
        }
      case None =>
        action(params)
    }
  }

  def debugDiscovery(params: DebugDiscoveryParams): Future[DebugSession] =
    afterCompilationFinished(params)(debugDiscovery.debugDiscovery)
      .flatMap(debugProvider.asSession(_, noDebug = false))

  def runClosest(params: DebugDiscoveryParams): Future[DebugSession] =
    afterCompilationFinished(params)(debugDiscovery.debugDiscovery)
      .flatMap(debugProvider.asSession(_, noDebug = false))

  def createDebugSession(
      target: b.BuildTargetIdentifier
  ): Future[DebugSession] =
    debugProvider
      .createDebugSession(target)
      .flatMap(debugProvider.asSession(_, noDebug = false))

  def testClassSearch(
      params: DebugUnresolvedTestClassParams
  ): DebugProvider.TestClassSearch =
    new DebugProvider.TestClassSearch(debugProvider, params)

  def mainClassSearch(
      params: DebugUnresolvedMainClassParams
  ): DebugProvider.MainClassSearch =
    new DebugProvider.MainClassSearch(debugProvider, params)

  def startTestSuite(
      target: b.BuildTarget,
      params: ScalaTestSuitesDebugRequest,
  ): Future[DebugSession] = debugProvider
    .startTestSuite(target, params)
    .flatMap(debugProvider.asSession(_, noDebug = params.noDebug))

  def startDebugProvider(
      params: b.DebugSessionParams,
      noDebug: Boolean,
  ): Future[DebugSession] = {
    val targets = params.getTargets.asScala.toSeq
    val externalTargets = targets.filterNot { target =>
      buildTargets
        .buildServerOf(target)
        .exists(c => MbtBuildServer.isMbtServer(c.name))
    }
    debugProvider
      .ensureNoWorkspaceErrors(externalTargets)
      .flatMap(_ => debugProvider.asSession(params, noDebug))
  }

  def discoverMainClasses(
      unresolvedParams: DebugDiscoveryParams
  ): Future[b.DebugSessionParams] =
    afterCompilationFinished(unresolvedParams)(
      debugDiscovery.runCommandDiscovery
    )

  def supportsBuildTarget(
      target: b.BuildTargetIdentifier
  ): Option[b.BuildTarget] = buildTargets.info(target)

  val scalaCli: ScalaCliServers = register(
    new ScalaCliServers(
      () => compilers,
      compilations,
      workDoneProgress,
      buffers,
      () => indexer.index(() => (), TaskProgress.empty),
      () => diagnostics,
      tables,
      () => buildClient,
      languageClient,
      () => clientConfig.initialConfig,
      () => userConfig,
      parseTreesAndPublishDiags,
      buildTargets,
      maxScalaCliServers,
    )
  )

  def buildData(): Seq[Indexer.BuildTool]

  def resetService(): Unit = {
    interactiveSemanticdbs.reset()
    buildClient.reset()
    semanticDBIndexer.reset()
    worksheetProvider.reset()
    symbolSearch.reset()
    buildTargets.resetActivePlatforms()
  }

  def fileWatcher: FileWatcher

  protected def indexer: Indexer

  def projectInfo: MetalsServiceInfo

  val doctor: Doctor =
    new Doctor(
      folder,
      buildTargets,
      diagnostics,
      languageClient,
      tables,
      clientConfig,
      mtagsResolver,
      getVisibleName,
      projectInfo,
    )

  val folderReportsZippper: FolderReportsZippper =
    FolderReportsZippper(doctor, reports)

  protected def check(): Unit = {
    doctor.check(headDoctor)
  }

  protected def onWorksheetChanged(
      paths: Seq[AbsolutePath]
  ): Future[Unit] = {
    paths
      .find { path =>
        if (clientConfig.isDidFocusProvider()) {
          focusedDocument.contains(path) &&
          path.isWorksheet
        } else {
          path.isWorksheet
        }
      }
      .fold(Future.successful(()))(
        worksheetProvider.evaluateAndPublish(_, EmptyCancelToken)
      )
      .flatMap { _ =>
        // we need to refresh tokens for worksheets since dependencies could have been added
        languageClient.refreshSemanticTokens().asScala.map(_ => ())
      }
  }

  def definitionOrReferences(
      positionParams: TextDocumentPositionParams,
      token: CancelToken = EmptyCancelToken,
      definitionOnly: Boolean = false,
  ): Future[DefinitionResult] = {
    val source = positionParams.getTextDocument.getUri.toAbsolutePath
    if (source.isScalaFilename || source.isJavaFilename) {
      val semanticDBDoc =
        semanticdbs.textDocument(source).documentIncludingStale
      (for {
        doc <- semanticDBDoc
        positionOccurrence = definitionProvider.positionOccurrence(
          source,
          positionParams.getPosition,
          doc,
        )
        occ <- positionOccurrence.occurrence
      } yield occ) match {
        case Some(occ) =>
          if (occ.role.isDefinition && !definitionOnly)
            getReferencesForGoToDefinition(positionParams, token)
          else definitionResult(positionParams, token)
        case None =>
          definitionResult(positionParams, token).flatMap { definition =>
            def isOnDefinition = definition.locations.asScala.exists(
              _.getRange().encloses(positionParams.getPosition())
            )
            if (!definitionOnly && isOnDefinition)
              getReferencesForGoToDefinition(positionParams, token)
            else Future.successful(definition)
          }
      }
    } else {
      Future.successful(DefinitionResult.empty)
    }
  }

  private def getReferencesForGoToDefinition(
      positionParams: TextDocumentPositionParams,
      token: CancelToken,
  ) = {
    val refParams = new ReferenceParams(
      positionParams.getTextDocument(),
      positionParams.getPosition(),
      new ReferenceContext(false),
    )
    referencesResult(refParams).flatMap { results =>
      if (results.flatMap(_.locations).isEmpty) {
        definitionResult(positionParams, token)
      } else {
        Future.successful(
          DefinitionResult(
            locations = getSortedLocations(results),
            symbol = results.head.symbol,
            definition = None,
            semanticdb = None,
            querySymbol = results.head.symbol,
          )
        )
      }
    }
  }

  /**
   * Returns textDocument/definition in addition to the resolved symbol.
   *
   * The resolved symbol is used for testing purposes only.
   */
  def definitionResult(
      position: TextDocumentPositionParams,
      token: CancelToken = EmptyCancelToken,
  ): Future[DefinitionResult] = {
    val source = position.getTextDocument.getUri.toAbsolutePath
    val timer = new Timer(time)
    if (
      source.isScalaFilename || source.isJavaFilename || source.isProtoFilename
    ) {
      val result =
        timerProvider.timedThunk(
          "definition",
          clientConfig.initialConfig.statistics.isDefinition,
        )(
          definitionProvider.definition(source, position, token)
        )
      result.onComplete {
        case Success(value) =>
          // Record what build target this dependency source (if any) was jumped from,
          // needed to know what classpath to compile the dependency source with.
          interactiveSemanticdbs.didDefinition(source, value)
        case _ =>
      }
      result.onComplete {
        case Success(value) =>

          metrics.recordEvent(
            Event
              .duration("definition", timer.elapsed)
              .withLanguage(source.toJLanguage)
              .withLanguageTarget(value.locations.asScala)
              .withLabel("symbol", value.symbol)
              .withLabel("success", (!value.isEmpty).toString)
          )
        case Failure(_) =>
          metrics.recordEvent(
            Event
              .duration("definition", timer.elapsed)
              .withLanguage(source.toJLanguage)
              .withLabel("symbol", Symbols.None)
              .withLabel("success", "false")
          )
      }
      result
    } else {
      // Ignore non-scala files.
      Future.successful(DefinitionResult.empty)
    }
  }

  protected def newSymbolIndex(): OnDemandSymbolIndex = {
    new OnDemandSymbolIndex(
      onError = {
        case e @ (_: ParseException | _: TokenizeException) =>
          scribe.error(e.toString)
        case e: IndexingExceptions.InvalidJarException =>
          scribe.warn(s"invalid jar: ${e.path}", e.getCause)
        case e: IndexingExceptions.PathIndexingException =>
          scribe.error(s"issues while parsing: ${e.path}", e.getCause)
        case e: IndexingExceptions.InvalidSymbolException =>
          reports.incognito.create(() =>
            Report(
              "invalid-symbol",
              s"""Symbol: ${e.symbol}""".stripMargin,
              e,
            )
          )
          scribe.error(s"searching for `${e.symbol}` failed", e.getCause)
        case _: NoSuchFileException =>
        // only comes for badly configured jar with `/Users` path added.
        case NonFatal(e) =>
          scribe.error("unexpected error during source scanning", e)
      },
      toIndexSource = path => sourceMapper.mappedTo(path).getOrElse(path),
      isClasspathDefinitionIndexEnabled = () =>
        clientConfig.definitionIndexStrategy().isClasspath,
      mtags = () => mtags,
    )
  }

  protected def clearFolders(folders: AbsolutePath*): Unit = {
    try {
      folders.foreach(_.deleteRecursively())
    } catch {
      case e: Throwable =>
        languageClient.showMessage(Messages.ResetWorkspaceFailed)
        scribe.error(
          s"Error while deleting directories inside ${folders.mkString(", ")}",
          e,
        )
    }
  }

  def getTastyForURI(uri: URI): Future[Either[String, String]] =
    fileDecoderProvider.getTastyForURI(uri)
}
