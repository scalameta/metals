package scala.meta.internal.metals

import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.atomic.AtomicReference

import scala.concurrent.ExecutionContextExecutorService
import scala.concurrent.Future
import scala.concurrent.Promise

import scala.meta.infra.FeatureFlagProvider
import scala.meta.infra.MonitoringClient
import scala.meta.internal.builds.ShellRunner
import scala.meta.internal.metals.Indexer.BuildTool
import scala.meta.internal.metals.MetalsEnrichments.*
import scala.meta.internal.metals.clients.language.ConfiguredLanguageClient
import scala.meta.internal.metals.doctor.HeadDoctor
import scala.meta.internal.metals.doctor.MetalsServiceInfo
import scala.meta.internal.metals.mbt.MbtBuild
import scala.meta.internal.metals.scalacli.ScalaCliAutoStart
import scala.meta.internal.metals.watcher.FileWatcher
import scala.meta.internal.metals.watcher.NoopFileWatcher
import scala.meta.internal.mtags.Semanticdbs
import scala.meta.internal.parsing.ClassFinder
import scala.meta.io.AbsolutePath

import ch.epfl.scala.bsp4j.DidChangeBuildTarget
import org.eclipse.lsp4j.DidCloseTextDocumentParams
import org.eclipse.lsp4j.DidOpenTextDocumentParams
import org.eclipse.lsp4j.InitializeParams

class FallbackMetalsLspService(
    ec: ExecutionContextExecutorService,
    override val sh: ScheduledExecutorService,
    serverInputs: MetalsServerInputs,
    override val languageClient: ConfiguredLanguageClient,
    initializeParams: InitializeParams,
    override val clientConfig: ClientConfiguration,
    override val statusBar: StatusBar,
    getFocusedDocument: () => Option[AbsolutePath],
    override val shellRunner: ShellRunner,
    override val timerProvider: TimerProvider,
    override val folder: AbsolutePath,
    folderVisibleName: Option[String],
    headDoctor: HeadDoctor,
    override val workDoneProgress: WorkDoneProgress,
    bspStatus: BspStatus,
    featureFlags: FeatureFlagProvider,
    monitoringClient: MonitoringClient,
    moduleStatus: ModuleStatus,
    workspaceFolders: () => Seq[AbsolutePath],
) extends MetalsLspService(
      ec,
      sh,
      serverInputs,
      languageClient,
      initializeParams,
      clientConfig,
      statusBar,
      getFocusedDocument,
      timerProvider,
      folder,
      folderVisibleName,
      headDoctor,
      bspStatus,
      workDoneProgress,
      maxScalaCliServers = 10,
      featureFlags,
      monitoringClient,
      moduleStatus,
    ) {

  val buildServerPromise: Promise[Unit] = Promise.successful(())
  indexingPromise.success(())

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

  private val files: AtomicReference[Set[AbsolutePath]] = new AtomicReference(
    Set.empty
  )
  override protected val semanticdbs: Semanticdbs = interactiveSemanticdbs
  override val fileWatcher: FileWatcher = NoopFileWatcher
  override val projectInfo: MetalsServiceInfo =
    MetalsServiceInfo.FallbackService

  override val indexer: Indexer = Indexer(this, () => MbtBuild.empty)

  def buildData(): Seq[BuildTool] =
    if (userConfig.scalaCliEnabled)
      scalaCli.lastImportedBuilds.map { (lastImportedBuild, buildTargetsData) =>
        Indexer
          .BuildTool("scala-cli", buildTargetsData, lastImportedBuild)
      }
    else
      Nil

  override def didClose(params: DidCloseTextDocumentParams): Unit = {
    val path = params.getTextDocument.getUri.toAbsolutePath
    files.getAndUpdate(_ - path)
    super.didClose(params)
    scalaCli.stop(path).map(_ => diagnostics.didDelete(path)): Unit
  }

  override def didOpen(
      params: DidOpenTextDocumentParams
  ): CompletableFuture[Unit] = {
    val path = params.getTextDocument.getUri.toAbsolutePath
    if (skipOutOfWorkspace(path)) CompletableFuture.completedFuture(())
    else super.didOpen(params)
  }

  override def maybeImportFileAndLoad(
      path: AbsolutePath,
      load: () => Future[Unit],
  ): Future[Unit] = {
    if (skipOutOfWorkspace(path)) Future.unit
    else {
      for {
        _ <-
          if (!ScalaCliAutoStart.shouldAutoStart(path, workspaceFolders()))
            Future.unit
          else {
            val prev = files.getAndUpdate(_ + path)
            if (prev.contains(path)) Future.unit
            else scalaCli.start(path)
          }
        _ <- load()
      } yield ()
    }
  }

  private def skipOutOfWorkspace(path: AbsolutePath): Boolean = {
    val skip =
      ScalaCliAutoStart.isOutsideWorkspace(path, workspaceFolders())
    if (skip && path.isScalaOrJava) {
      scribe.warn(
        s"Not starting Scala CLI for out-of-workspace file (it can be started manually): $path"
      )
    }
    skip
  }

  override protected def onBuildTargetChanges(
      params: DidChangeBuildTarget
  ): Unit = {
    compilations.cancel()
    val scalaCliAffectedServers = params.getChanges.asScala
      .flatMap { change =>
        buildTargets.buildServerOf(change.getTarget)
      }
      .flatMap(conn => scalaCli.servers.find(_ == conn))
    importAfterScalaCliChanges(scalaCliAffectedServers)
  }

  override protected def onInitialized(): Future[Unit] = Future.unit
}

object FallbackMetalsLspService {
  def path(): AbsolutePath = {
    val uri = Files.createTempDirectory(s"fallback-service")
    scribe.debug(s"creating tmp directory $uri for fallback service in")
    uri.toFile.deleteOnExit()
    AbsolutePath(uri)
  }
}
