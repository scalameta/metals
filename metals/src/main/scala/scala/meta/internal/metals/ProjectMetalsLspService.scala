package scala.meta.internal.metals

import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.atomic.AtomicBoolean

import scala.concurrent.ExecutionContext
import scala.concurrent.ExecutionContextExecutorService
import scala.concurrent.Future
import scala.util.Failure
import scala.util.Success

import scala.meta.infra.FeatureFlagProvider
import scala.meta.infra.MonitoringClient
import scala.meta.internal.bsp.BspConfigGenerator
import scala.meta.internal.bsp.BspSession
import scala.meta.internal.bsp.BuildChange
import scala.meta.internal.bsp.ScalaCliBspScope
import scala.meta.internal.builds.BuildServerProvider
import scala.meta.internal.builds.BuildTools
import scala.meta.internal.builds.ScalaCliBuildTool
import scala.meta.internal.builds.ShellRunner
import scala.meta.internal.metals.MetalsEnrichments.*
import scala.meta.internal.metals.bloop.BloopServers
import scala.meta.internal.metals.clients.language.ConfiguredLanguageClient
import scala.meta.internal.metals.config.BuildChangedAction
import scala.meta.internal.metals.config.UserConfiguration
import scala.meta.internal.metals.data.ResetWorkspaceState
import scala.meta.internal.metals.doctor.HeadDoctor
import scala.meta.internal.metals.doctor.MetalsServiceInfo
import scala.meta.internal.metals.mbt.MbtBuildServer
import scala.meta.internal.metals.mbt.MbtDebugLauncher
import scala.meta.internal.metals.mbt.MbtDebugSessionStarter
import scala.meta.internal.metals.mcp.McpCompiler
import scala.meta.internal.metals.mcp.McpDependencyFinder
import scala.meta.internal.metals.mcp.McpQueryEngine
import scala.meta.internal.metals.mcp.McpSymbolSearch
import scala.meta.internal.metals.mcp.McpTestRunner
import scala.meta.internal.metals.mcp.MetalsMcpServer
import scala.meta.internal.metals.mcp.MetalsMcpStdioServer
import scala.meta.internal.metals.mcp.ScalafixLlmRuleProvider
import scala.meta.internal.metals.mcp.ScalafmtRunner
import scala.meta.internal.metals.watcher.FileWatcher
import scala.meta.internal.metals.watcher.FileWatcherEvent
import scala.meta.internal.metals.watcher.FileWatcherEvent.EventType
import scala.meta.internal.metals.watcher.NoopFileWatcher
import scala.meta.internal.metals.watcher.ProjectFileWatcher
import scala.meta.internal.mtags.SemanticdbPath
import scala.meta.internal.mtags.Semanticdbs
import scala.meta.internal.parsing.ClassFinder
import scala.meta.internal.tvp.FolderTreeViewProvider
import scala.meta.io.AbsolutePath

import ch.epfl.scala.bsp4j as b
import org.eclipse.lsp4j.DidChangeTextDocumentParams
import org.eclipse.lsp4j.DidSaveTextDocumentParams
import org.eclipse.lsp4j.InitializeParams
import org.eclipse.lsp4j.MessageType

class ProjectMetalsLspService(
    ec: ExecutionContextExecutorService,
    override val sh: ScheduledExecutorService,
    serverInputs: MetalsServerInputs,
    override val languageClient: ConfiguredLanguageClient,
    initializeParams: InitializeParams,
    override val clientConfig: ClientConfiguration,
    override val statusBar: StatusBar,
    focusedDocument: () => Option[AbsolutePath],
    override val timerProvider: TimerProvider,
    initTreeView: () => Unit,
    override val folder: AbsolutePath,
    folderVisibleName: Option[String],
    headDoctor: HeadDoctor,
    bspStatus: BspStatus,
    override val workDoneProgress: WorkDoneProgress,
    maxScalaCliServers: Int,
    featureFlags: FeatureFlagProvider,
    metrics: MonitoringClient,
    moduleStatus: ModuleStatus,
) extends MetalsLspService(
      ec,
      sh,
      serverInputs,
      languageClient,
      initializeParams,
      clientConfig,
      statusBar,
      focusedDocument,
      timerProvider,
      folder,
      folderVisibleName,
      headDoctor,
      bspStatus,
      workDoneProgress,
      maxScalaCliServers,
      featureFlags,
      metrics,
      moduleStatus,
    ) {

  scribe.debug(clientConfig.toString())

  private val SemanticdbExecutionContext =
    ExecutionContext.fromExecutor(Executors.newFixedThreadPool(10))
  import serverInputs.*

  override val shellRunner: ShellRunner = register {
    new ShellRunner(time, workDoneProgress, () => userConfig)
  }

  protected val buildTools: BuildTools = new BuildTools(
    folder,
    bspGlobalDirectories,
    () => userConfig,
    serverInputs.initialServerConfig,
    () => tables.buildServers.selectedServer().nonEmpty,
    charset,
    shellRunner,
    ec,
    Some(mbt2),
  )

  override protected def discoverMbtClassesFromIndex: Boolean =
    buildTools.discoverMbtClassesFromIndex

  override def indexer: Indexer = connectionProvider
  def buildServerPromise = connectionProvider.buildServerPromise

  def connect[T](config: ConnectRequest): Future[BuildChange] =
    workDoneProgress.trackProgressFuture(
      config.userMessage,
      progress => connectionProvider.Connect.connect(config, progress),
      metricName = config.metricName,
    )

  override val fileWatcher: FileWatcher =
    if (watchFiles || (Testing.isEnabled && !Testing.isFileWatchingDisabled))
      // Use the file watcher when no LSP client sends file events (standalone MCP server), and in tests that rely on them.
      register(
        new ProjectFileWatcher(
          initialServerConfig,
          () => folder,
          buildTargets,
          fileWatchFilter,
          params => {
            didChangeWatchedFiles(params)
          },
        )
      )
    else
      // In production, rely on file watching notifications from the LSP client (VS Code, etc). Starting a file watcher
      // on every build sync ends up being expensive in large projects.
      NoopFileWatcher

  override protected def fileDecoderProvider: FileDecoderProvider =
    new FileDecoderProvider(
      folder,
      compilers,
      buildTargets,
      () => userConfig,
      shellRunner,
      optFileSystemSemanticdbs,
      interactiveSemanticdbs,
      languageClient,
      new ClassFinder(trees),
    )

  protected val bspConfigGenerator: BspConfigGenerator = new BspConfigGenerator(
    folder,
    languageClient,
    shellRunner,
    () => userConfig,
  )

  protected val fileSystemSemanticdbs: FileSystemSemanticdbs =
    new FileSystemSemanticdbs(
      buildTargets,
      charset,
      folder,
      fingerprints,
      scalaCli,
    )

  override def optFileSystemSemanticdbs(): Option[FileSystemSemanticdbs] =
    Some(fileSystemSemanticdbs)

  override protected val warnings: ProjectWarnings = new ProjectWarnings(
    folder,
    buildTargets,
    statusBar,
    clientConfig.icons(),
    buildTools,
    compilations.isCurrentlyCompiling,
  )

  val buildToolProvider: BuildToolProvider = new BuildToolProvider(
    buildTools,
    tables,
    folder,
    warnings,
    languageClient,
    userConfigPromise.future.map(_ => userConfig.preferredBuildServer),
    () => userConfig,
  )

  protected val bloopServers: BloopServers = new BloopServers(
    buildClient,
    languageClient,
    tables,
    clientConfig.initialConfig,
    workDoneProgress,
    sh,
  )

  private def mbtDebugStarter(): Option[MbtDebugSessionStarter] =
    buildTools.current().collectFirst { case buildTool: MbtDebugLauncher =>
      new MbtDebugSessionStarter(
        debugProvider.debugConfigCreator,
        buildTool = buildTool,
        userJavaHome = () => userConfig.javaHome,
        workDoneProgress = workDoneProgress,
        buildTargetClasses = buildTargetClasses,
        testProvider = testProvider,
        debugServerStartTimeoutSeconds =
          clientConfig.initialConfig.debugServerStartTimeout,
      )(using ec)
    }

  val connectionProvider: ConnectionProvider = {
    val provider = new ConnectionProvider(
      buildToolProvider,
      compilations,
      buildTools,
      buffers,
      compilers,
      scalaCli,
      bloopServers,
      shellRunner,
      bspConfigGenerator,
      check,
      doctor,
      initTreeView,
      diagnostics,
      charset,
      buildClient,
      bspGlobalDirectories,
      connectionBspStatus,
      mainBuildTargetsData,
      this,
      syncStatusReporter,
      () => mbtBuild,
      mbtDebugStarter = () => mbtDebugStarter(),
    )
    provider.buildServerPromise.future.onComplete(_ => moduleStatus.refresh())
    provider
  }

  override protected def reconnectAfterMbtJsonChange(): Future[Unit] =
    if (bspSession.exists(s => MbtBuildServer.isMbtServer(s.main.name)))
      connectionProvider.reloadCurrentSession()
    else Future.successful(())

  protected val onBuildChanged: BatchedFunction[AbsolutePath, Unit] =
    BatchedFunction.fromFuture[AbsolutePath, Unit](
      onBuildChangedUnbatched,
      "onBuildChanged",
    )

  protected val semanticdbs: Semanticdbs = AggregateSemanticdbs(
    List(
      fileSystemSemanticdbs,
      interactiveSemanticdbs,
    )
  )

  val gitHubIssueFolderInfo: GitHubIssueFolderInfo = new GitHubIssueFolderInfo(
    () => tables.buildTool.selectedBuildTool(),
    buildTargets,
    () => bspSession,
    connectionProvider.resolveBsp,
    buildTools,
  )

  protected def isMillBuildFile(path: AbsolutePath): Boolean = {
    buildTools.isMill && {
      val filename = path.toNIO.getFileName.toString
      filename == "build.mill" || filename == "build.mill.yaml" || filename == "build.mill.scala" || filename == "build.sc"
    }
  }

  private val isMcpServerRunning = new AtomicBoolean(false)

  lazy val mcpSearch = new McpSymbolSearch(
    definitionIndex,
    workspaceSymbols,
    () => mtags,
  )

  lazy val mcpQueryEngine =
    new McpQueryEngine(
      compilers,
      symbolDocs,
      buildTargets,
      referencesProvider,
      scalaVersionSelector,
      mcpSearch,
      () => mtags,
      folder,
      initialServerConfig.maxMcpSearchResults,
    )

  lazy val mcpCompiler =
    new McpCompiler(
      folder,
      compilations,
      diagnostics,
      buildTargets,
      initialServerConfig.maxMcpCompileDiagnostics,
    )

  lazy val mcpDependencyFinder =
    new McpDependencyFinder(folder, scalaVersionSelector)

  lazy val mcpTestRunner =
    new McpTestRunner(
      debugProvider,
      buildTargets,
      compilations,
      folder,
      () => userConfig,
      mcpSearch,
    )

  val scalafixLlmRuleProvider = new ScalafixLlmRuleProvider(
    folder,
    scalafixProvider,
    () => userConfig,
    languageClient,
    buildTargets,
    scalaVersionSelector,
    compilations,
  )

  val scalafmtRunner = new ScalafmtRunner(folder, () => userConfig)

  def startMcpServer(): Future[Unit] =
    startMcpServer(useStdio = false)

  def startMcpStdioServer(): Future[Unit] =
    startMcpServer(useStdio = true)

  private def startMcpServer(useStdio: Boolean): Future[Unit] =
    Future {
      if (!isMcpServerRunning.getAndSet(true)) {
        if (useStdio) {
          register(
            new MetalsMcpStdioServer(
              mcpQueryEngine,
              folder,
              mcpCompiler,
              () => focusedDocument(),
              buildTargets,
              mcpTestRunner,
              userConfig.mcpClient.getOrElse(
                initializeParams.getClientInfo().getName()
              ),
              getVisibleName,
              connectionProvider,
              mcpDependencyFinder,
              scalafmtRunner,
              scalafixLlmRuleProvider,
              indexingPromise,
              doctor,
            )
          ).run()
        } else {
          register(
            new MetalsMcpServer(
              mcpQueryEngine,
              folder,
              mcpCompiler,
              () => focusedDocument(),
              buildTargets,
              mcpTestRunner,
              userConfig.mcpClient.getOrElse(
                initializeParams.getClientInfo().getName()
              ),
              getVisibleName,
              languageClient,
              connectionProvider,
              mcpDependencyFinder,
              scalafmtRunner,
              scalafixLlmRuleProvider,
              indexingPromise,
              doctor,
            )
          ).run()
        }
      }
    }.recoverWith { case e: Exception =>
      isMcpServerRunning.set(false)
      scribe.error("Error starting MCP server", e)
      Future.failed(e)
    }

  override def didChange(
      params: DidChangeTextDocumentParams
  ): CompletableFuture[Unit] = {
    val path = params.getTextDocument.getUri.toAbsolutePath
    super
      .didChange(params)
      .asScala
      .map(_ => treeView.onWorkspaceFileDidChange(path))
      .asJava
  }

  override def didSave(
      params: DidSaveTextDocumentParams
  ): CompletableFuture[Unit] = {
    val path = params.getTextDocument.getUri.toAbsolutePath
    super
      .didSave(params)
      .asScala
      .map(_ => maybeImportScript(path))
      .map { _ =>
        treeView.onWorkspaceFileDidChange(path)
      }
      .asJava
  }

  override protected def onChange(paths: Seq[AbsolutePath]): Future[Unit] = {
    Future
      .sequence(List(super.onChange(paths), onBuildChanged(paths)))
      .ignoreValue
  }

  override def onDelete(path: AbsolutePath): Future[Unit] = {
    Future
      .sequence(
        List(
          super.onDelete(path),
          Future(treeView.onWorkspaceFileDidChange(path)),
        )
      )
      .ignoreValue
  }

  /**
   * If there is no auto-connectable build server and no supported build tool is found
   * we assume it's a scala-cli project.
   */
  def maybeSetupScalaCli(): Future[Unit] = {
    if (
      !buildTools.isAutoConnectable()
      && !buildTools.hasMbtImporters
      && buildTools.loadSupported().isEmpty
      && (folder.isScalaProject() || focusedDocument().exists(_.isScala))
    ) {
      scalaCli.setupIDE(folder)
    } else Future.successful(())
  }

  protected def onInitialized(): Future[Unit] = {
    val startMcp =
      if (userConfig.startMcpServer) startMcpServer()
      else Future.unit

    val setUpScalaCli = connectionProvider.withWillGenerateBspConfig {
      for {
        _ <- maybeSetupScalaCli()
        _ <- connectionProvider.fullConnect()
      } yield ()
    }
    Future.sequence(List(startMcp, setUpScalaCli)).ignoreValue
  }

  def onBuildChangedUnbatched(
      paths: Seq[AbsolutePath]
  ): Future[Unit] = {
    if (connectionProvider.willGenerateBspConfig) {
      Future.unit
    } else if (
      bspSession.exists(s => MbtBuildServer.isMbtServer(s.main.name))
    ) {
      val mbtImporters = buildTools.mbtImporters(
        shellRunner,
        () => userConfig,
        Some(languageClient),
        Some(tables),
      )
      if (paths.exists(path => mbtImporters.exists(_.isBuildRelated(path))))
        connectionProvider.runMbtReimport(mbtImporters)
      else
        Future.unit
    } else if (userConfig.buildChangedAction == BuildChangedAction.None) {
      Future.unit
    } else {
      val changedBuilds = paths.flatMap(buildTools.isBuildRelated)
      tables.buildTool.selectedBuildTool() match {
        case None if changedBuilds.nonEmpty =>
          scribe.info(s"Detected new build tool in ${paths.mkString(", ")}")
          connectionProvider.fullConnect()
        // used build tool changed
        case Some(chosenBuildTool) if changedBuilds.contains(chosenBuildTool) =>
          workDoneProgress.trackProgressFuture(
            "Changed",
            progress =>
              connectionProvider
                .slowConnectToBuildServer(forceImport = false, progress)
                .ignoreValue,
          )
        // maybe new build tool added
        case Some(chosenBuildTool) if changedBuilds.nonEmpty =>
          onBuildToolsAdded(chosenBuildTool, changedBuilds)
        case _ => Future.unit
      }
    }
  }

  private def onBuildToolsAdded(
      currentBuildToolName: String,
      newBuildToolsChanged: Seq[String],
  ): Future[Unit] = {
    val supportedBuildTools = buildTools.loadSupported()
    val maybeBuildChange = for {
      currentBuildTool <- supportedBuildTools.find(
        _.executableName == currentBuildToolName
      )
      newBuildTool <- newBuildToolsChanged
        .filter(buildTools.newBuildTool)
        .flatMap(addedBuildName =>
          supportedBuildTools.find(
            _.executableName == addedBuildName
          )
        )
        .headOption
    } yield {
      buildToolProvider
        .onNewBuildToolAdded(newBuildTool, currentBuildTool)
        .flatMap { switch =>
          if (switch)
            workDoneProgress.trackProgressFuture(
              "Added",
              progress =>
                connectionProvider
                  .slowConnectToBuildServer(forceImport = false, progress)
                  .ignoreValue,
            )
          else Future.successful(BuildChange.None)
        }
    }.ignoreValue
    maybeBuildChange.getOrElse(Future.unit)
  }

  protected def updateBspJavaHome(session: BspSession): Future[Any] = {
    if (session.main.isBazel) {
      languageClient.showMessage(
        MessageType.Warning,
        "Java home setting is not available for Bazel bsp, please use env var instead.",
      )
      Future.successful(())
    } else {
      languageClient
        .showMessageRequest(
          Messages.ProjectJavaHomeUpdate
            .params(isRestart = !session.main.isBloop),
          defaultTo = () => {
            languageClient.showMessage(
              Messages.ProjectJavaHomeUpdate
                .notificationParams()
            )
            Messages.ProjectJavaHomeUpdate.notNow
          },
        )
        .asScala
        .flatMap {
          case Messages.ProjectJavaHomeUpdate.restart =>
            if (session.main.isBloop)
              workDoneProgress.trackProgressFuture(
                "Updated Java Home",
                progress =>
                  connectionProvider
                    .slowConnectToBuildServer(forceImport = true, progress)
                    .ignoreValue,
              )
            else
              buildToolProvider.buildTool
                .map { case bt: BuildServerProvider =>
                  connect(GenerateBspConfigAndConnect(bt, true))
                }
                .getOrElse(Future.unit)
          case Messages.ProjectJavaHomeUpdate.notNow =>
            Future.successful(())
        }
    }
  }

  protected def maybeAmendScalaCliBspConfig(
      file: AbsolutePath
  ): Future[Unit] = {
    def isScalaCli = bspSession.exists(_.main.isScalaCLI)
    def isScalaFile =
      file.toString.isScala || file.isJava
    if (
      isScalaCli && isScalaFile &&
      buildTargets.inverseSources(file).isEmpty &&
      file.toNIO.startsWith(folder.toNIO) &&
      !ScalaCliBspScope.inScope(folder, file)
    ) {
      languageClient
        .showMessageRequest(
          FileOutOfScalaCliBspScope.askToRegenerateConfigAndRestartBsp(
            file.toNIO
          ),
          defaultTo = () => { FileOutOfScalaCliBspScope.regenerateAndRestart },
        )
        .asScala
        .flatMap {
          case FileOutOfScalaCliBspScope.regenerateAndRestart =>
            val buildTool = ScalaCliBuildTool(folder, folder, () => userConfig)
            connect(GenerateBspConfigAndConnect(buildTool)).ignoreValue
          case FileOutOfScalaCliBspScope.openDoctor =>
            headDoctor.executeRunDoctor()
            Future.successful(())
          case _ => Future.successful(())
        }
    } else Future.successful(())
  }

  /**
   * Callback that is executed on a file change event by the file watcher.
   *
   * Note that if you are adding processing of another kind of a file, be sure
   * to include it in the [[fileWatchFilter]]
   *
   * This method is run synchronously in the FileWatcher, so it should not do
   * anything expensive on the main thread
   */
  protected def didChangeWatchedFiles(
      event: FileWatcherEvent
  ): CompletableFuture[Unit] = {
    val path = AbsolutePath(event.path)
    val isScalaOrJava = path.isScalaOrJava
    if (isScalaOrJava && event.eventType == EventType.Delete) {
      onDelete(path).asJava
    } else if (
      isScalaOrJava &&
      !path.isDirectory &&
      !savedFiles.isRecentlyActive(path) &&
      !buffers.contains(path)
    ) {
      val futures = List.newBuilder[Future[Unit]]
      event.eventType match {
        case EventType.CreateOrModify =>
          futures += onCreate(path).ignoreValue
        case _ =>
      }
      futures += onChange(List(path)).ignoreValue
      Future.sequence(futures.result()).ignoreValue.asJava
    } else if (path.isSemanticdb) {
      val semanticdbPath = SemanticdbPath(path)
      def changeSemanticdb = {
        event.eventType match {
          case EventType.Delete =>
            semanticDBIndexer.onDelete(semanticdbPath)
          case EventType.CreateOrModify =>
            semanticDBIndexer.onChange(semanticdbPath)
          case EventType.Overflow =>
            semanticDBIndexer.onOverflow(semanticdbPath)
        }
      }
      Future(changeSemanticdb)(using SemanticdbExecutionContext).asJava
    } else {
      CompletableFuture.completedFuture(())
    }
  }

  private val popupChoiceReset: PopupChoiceReset = new PopupChoiceReset(
    tables,
    languageClient,
    headDoctor.executeRefreshDoctor,
    () =>
      workDoneProgress.trackProgressFuture(
        "Reset",
        progress =>
          connectionProvider
            .slowConnectToBuildServer(forceImport = true, progress),
      ),
    () => switchBspServer(),
  )

  def projectInfo: MetalsServiceInfo =
    MetalsServiceInfo.ProjectService(
      () => bspSession,
      connectionProvider.resolveBsp,
      buildTools,
      connectionBspStatus,
      () => getProjectsJavaInfo,
      featureFlags,
    )

  private def getProjectsJavaInfo: Option[JavaInfo] = {
    val fromScalaTarget =
      for {
        scalaTarget <- mainBuildTargetsData.allScala.headOption
        home <- scalaTarget.jvmHome.flatMap(_.toAbsolutePathSafe)
        version <- scalaTarget.jvmVersion
          .flatMap(JdkVersion.parse)
          .orElse(JdkVersion.maybeJdkVersionFromJavaHome(Some(home)))
      } yield JavaInfo(home.toString(), version)

    fromScalaTarget.orElse {
      val userJavaHome =
        bspSession.flatMap {
          // we don't respect `userConfig.javaHome` for Bazel
          case bs if bs.main.isBazel => None
          case _ => userConfig.javaHome
        }
      JavaInfo.getInfo(userJavaHome)
    }
  }

  def switchBspServer(): Future[BuildChange] =
    connectionProvider.switchBspServer()

  def resetPopupChoice(value: String): Future[Unit] =
    popupChoiceReset.reset(value)

  def interactivePopupChoiceReset(): Future[Unit] =
    popupChoiceReset.interactiveReset()

  def generateBspConfig(): Future[Unit] = {
    val servers: List[BuildServerProvider] =
      buildTools.loadSupported().collect {
        case buildTool: BuildServerProvider => buildTool
      }

    (servers match {
      case Nil =>
        scribe.warn(Messages.BspProvider.noBuildToolFound.toString())
        languageClient.showMessage(Messages.BspProvider.noBuildToolFound)
        Future.successful(())
      case buildTool :: Nil =>
        connect(
          GenerateBspConfigAndConnect(buildTool)
        ).ignoreValue
      case buildTools =>
        for {
          case Some(buildTool) <- bspConfigGenerator.chooseBuildServerProvider(
            buildTools
          )
          _ <- connect(
            GenerateBspConfigAndConnect(buildTool)
          )
        } yield ()
    })
  }

  def buildData(): Seq[Indexer.BuildTool] = {
    val result = Seq.newBuilder[Indexer.BuildTool]

    result += Indexer.BuildTool(
      "main",
      mainBuildTargetsData,
      ImportedBuild.fromList(
        bspSession.map(_.lastImportedBuild).getOrElse(Nil)
      ),
    )

    if (userConfig.scalaCliEnabled) {
      result ++= scalaCli.lastImportedBuilds.map {
        (lastImportedBuild, buildTargetsData) =>
          Indexer.BuildTool("scala-cli", buildTargetsData, lastImportedBuild)
      }
    }
    result.result()

  }

  def resetWorkspace(): Future[ResetWorkspaceState] = {
    for {
      _ <- compilations.clean(recompile = false)
      resetWorkspaceState = clearBuildToolFolders()
      _ = tables.cleanAll()
    } yield resetWorkspaceState
  }

  private def clearBuildToolFolders(): ResetWorkspaceState = {
    buildTools.dbBspPath match {
      case Some(dir) =>
        clearFolders(dir)
        ResetWorkspaceState(false)
      case _ =>
        val wasBloop = optProjectRoot match {
          // NOTE(olafurpg): optProjectRoot is seemingly always None?
          case Some(path) if buildTools.isBloop(path) =>
            true
          case Some(path) if buildTools.isBazelBsp =>
            clearFolders(
              path.resolve(Directories.bazelBsp),
              path.resolve(Directories.bsp),
            )
            false
          case Some(path) if buildTools.isBsp =>
            clearFolders(path.resolve(Directories.bsp))
            false
          case _ =>
            false
        }
        ResetWorkspaceState(wasBloop)
    }

  }

  val treeView =
    new FolderTreeViewProvider(
      new Folder(folder, folderVisibleName, true),
      buildTargets,
      definitionIndex,
      () => userConfig,
      scalaVersionSelector,
      languageClient,
      clientConfig,
      trees,
      buffers,
      () => mtags,
    )

  protected def onBuildTargetChanges(
      params: b.DidChangeBuildTarget
  ): Unit = {
    // Make sure that no compilation is running, if it is it might not get completed properly
    compilations.cancel()
    val otherChanges = params.getChanges.asScala

    val scalaCliServers = scalaCli.servers
    val groupedByServer = otherChanges.groupBy { change =>
      val connOpt = buildTargets.buildServerOf(change.getTarget)
      connOpt.flatMap(conn => scalaCliServers.find(_ == conn))
    }
    val scalaCliAffectedServers = groupedByServer.collect {
      case (Some(server), _) => server
    }
    val mainConnectionChanges = groupedByServer.get(None)

    importAfterScalaCliChanges(scalaCliAffectedServers)

    if (mainConnectionChanges.nonEmpty) {
      bspSession match {
        case None => scribe.warn("No build server connected")
        case Some(session) =>
          for {
            _ <- connect(ImportBuildAndIndex(session))
          } {
            if (userConfig.buildOnFocus) {
              focusedDocument().foreach(path => compilations.compileFile(path))
            }
          }
      }
    } else {
      syncStatusReporter.importFinished(focusedDocument().map(_.toString))
    }
  }

  override def onUserConfigUpdate(
      newConfig: UserConfiguration
  ): Future[Unit] = {
    val old = userConfig
    super.onUserConfigUpdate(newConfig)
    val startMcp =
      if (
        newConfig.startMcpServer && newConfig.startMcpServer != old.startMcpServer
      ) startMcpServer()
      else Future.unit
    val projectRootChanged =
      userConfig.customProjectRoot != old.customProjectRoot
    val slowConnect =
      if (
        projectRootChanged || userConfig.enableBestEffort != old.enableBestEffort
      ) {
        if (projectRootChanged) {
          tables.buildServers.reset()
        }
        tables.buildTool.reset()
        connectionProvider.fullConnect()
      } else Future.successful(())

    def resetDecorations =
      if (userConfig.inlayHints != old.inlayHints) {
        languageClient.refreshInlayHints().asScala
      } else Future.successful(())

    def restartBuildServer = bspSession
      .map { session =>
        if (session.main.isBloop) {
          bloopServers
            .ensureDesiredVersion(
              userConfig.currentBloopVersion,
              session.version,
              userConfig.bloopVersion.nonEmpty,
              old.bloopVersion.isDefined,
              () => connect(CreateSession(shutdownBuildServer = true)),
            )
            .flatMap { _ =>
              bloopServers.checkPropertiesChanged(
                old,
                newConfig,
                () => connect(CreateSession(shutdownBuildServer = true)),
              )
            }
            .flatMap { _ =>
              if (userConfig.javaHome != old.javaHome) {
                updateBspJavaHome(session)
              } else Future.unit
            }
        } else if (userConfig.javaHome != old.javaHome) {
          updateBspJavaHome(session)
        } else Future.unit
      }
      .getOrElse(Future.unit)

    for {
      _ <- slowConnect
      _ <- Future.sequence(List(restartBuildServer, resetDecorations, startMcp))
    } yield ()
  }

  def maybeImportScript(path: AbsolutePath): Option[Future[Unit]] = {
    val scalaCliPath = scalaCliDirOrFile(path)
    if (
      !path.isScalaScript ||
      !buildTargets.inverseSources(path).isEmpty ||
      scalaCli.loaded(scalaCliPath) ||
      isMillBuildFile(path)
    )
      None
    else {
      def doImportScalaCli(): Future[Unit] =
        scalaCli
          .start(scalaCliPath)
          .map { _ =>
            languageClient.showMessage(
              Messages.ImportScalaScript.ImportedScalaCli
            )
          }
          .recover { e =>
            languageClient.showMessage(
              Messages.ImportScalaScript.ImportFailed(path.toString)
            )
            scribe.warn(s"Error importing Scala CLI project $scalaCliPath", e)
          }

      val autoImportScalaCli =
        tables.dismissedNotifications.ScalaCliImportAuto.isDismissed

      def askAutoImport(notification: DismissedNotifications#Notification) =
        languageClient
          .showMessageRequest(
            Messages.ImportAllScripts.params(),
            defaultTo = () => { Messages.ImportAllScripts.importAll },
          )
          .asScala
          .onComplete {
            case Failure(e) =>
              scribe.warn("Error requesting automatic Scala scripts import", e)
            case Success(null) =>
              scribe.debug("Automatic Scala scripts import cancelled by user")
            case Success(resp) =>
              resp match {
                case Messages.ImportAllScripts.importAll =>
                  notification.dismissForever()
                case _ =>
              }
          }

      val futureRes =
        if (autoImportScalaCli) {
          doImportScalaCli()
        } else {
          languageClient
            .showMessageRequest(
              Messages.ImportScalaScript.params(),
              defaultTo = () => { Messages.ImportScalaScript.doImportScalaCli },
            )
            .asScala
            .flatMap { response =>
              if (response != null)
                response match {
                  case Messages.ImportScalaScript.doImportScalaCli =>
                    askAutoImport(
                      tables.dismissedNotifications.ScalaCliImportAuto
                    )
                    doImportScalaCli()
                  case _ => Future.unit
                }
              else {
                Future.unit
              }
            }
            .recover { e =>
              scribe.warn("Error requesting Scala script import", e)
            }
        }
      Some(futureRes)
    }
  }

  /**
   * Returns the absolute path or directory that ScalaCLI imports as ScalaCLI
   * scripts. By default, ScalaCLI tries to import the entire directory as
   * ScalaCLI scripts. However, we have to ensure that there are no clashes with
   * other existing sourceItems see:
   * https://github.com/scalameta/metals/issues/4447
   *
   * @param path
   *   the absolute path of the ScalaCLI script to import
   */
  def scalaCliDirOrFile(path: AbsolutePath): AbsolutePath = {
    val dir = path.parent
    val nioDir = dir.toNIO
    if (buildTargets.belongsToBuildTarget(nioDir)) path else dir
  }

  override def startScalaCli(path: AbsolutePath): Future[Unit] = {
    super.startScalaCli(scalaCliDirOrFile(path))
  }

  override def check(): Unit = {
    super.check()
    buildTools
      .current()
      .map(_.projectRoot)
      .toList match {
      case Nil => formattingProvider.validateWorkspace(folder)
      case paths =>
        paths.foreach(
          formattingProvider.validateWorkspace(_)
        )
    }
  }

  override protected def didCompileTarget(report: b.CompileReport): Unit = {
    if (!isReliableFileWatcher) {
      // NOTE(olafur) this step is exclusively used when running tests on
      // non-Linux computers to avoid flaky failures caused by delayed file
      // watching notifications. The SemanticDB indexer depends on file watching
      // notifications to pick up `*.semanticdb` file updates and there's no
      // reliable way to await until those notifications appear.
      for {
        targetroot <- buildTargets.targetRoots(report.getTarget)
        semanticdb = targetroot.resolve(Directories.semanticdb)
        generatedFile <- semanticdb.listRecursive
      } {
        val event = FileWatcherEvent.createOrModify(generatedFile.toNIO)
        didChangeWatchedFiles(event).get()
      }
    }
    super.didCompileTarget(report)
  }

  def maybeImportFileAndLoad(
      path: AbsolutePath,
      load: () => Future[Unit],
  ): Future[Unit] =
    for {
      _ <- maybeAmendScalaCliBspConfig(path)
      _ <- maybeImportScript(path).getOrElse(load())
    } yield ()

  override def resetService(): Unit = {
    super.resetService()
    treeView.reset()
  }

}
