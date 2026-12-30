package scala.meta.internal.metals

import java.util as ju
import java.util.concurrent.ForkJoinPool
import java.util.concurrent.TimeUnit

import scala.build.bsp.WrappedSourceItem
import scala.collection.mutable
import scala.collection.mutable.ArrayBuffer
import scala.collection.parallel.CollectionConverters.*
import scala.collection.parallel.ForkJoinTaskSupport
import scala.concurrent.ExecutionContextExecutorService
import scala.concurrent.Future
import scala.util.control.NonFatal

import scala.meta.Dialect
import scala.meta.dialects.*
import scala.meta.infra.Event
import scala.meta.inputs.Input
import scala.meta.internal.bsp.BspSession
import scala.meta.internal.builds.WorkspaceReload
import scala.meta.internal.metals.AdjustedLspData.LineColumn
import scala.meta.internal.metals.Indexer.BackgroundJob
import scala.meta.internal.metals.MetalsEnrichments.*
import scala.meta.internal.metals.mbt.MbtBuild
import scala.meta.internal.metals.mbt.MbtBuildServer
import scala.meta.internal.metals.mbt.OnDidChangeSymbolsParams
import scala.meta.internal.mtags.DependencyModule
import scala.meta.internal.mtags.IndexingResult
import scala.meta.internal.mtags.MavenCoordinates
import scala.meta.internal.mtags.MtagsIndexer
import scala.meta.internal.mtags.kotlin.KotlinMtags
import scala.meta.internal.semanticdb.Scala.*
import scala.meta.io.AbsolutePath
import scala.meta.metals.MetalsLanguageServer

import ch.epfl.scala.bsp4j as b
import org.eclipse.lsp4j as l
import org.eclipse.lsp4j.Position

// todo https://github.com/scalameta/metals/issues/4788
// clean () =>, use plain values

/**
 * Coordinates build target data fetching and caching, and the re-computation of various
 * indexes based on it.
 */
case class Indexer(indexProviders: IndexProviders, mbtBuild: () => MbtBuild)(
    using ReportContext
) {
  import indexProviders.*

  private given ec: ExecutionContextExecutorService = executionContext
  val sharedIndices: SqlSharedIndices = new SqlSharedIndices

  var bspSession: Option[BspSession] = Option.empty[BspSession]

  protected lazy val workspaceReload: WorkspaceReload = new WorkspaceReload(
    folder,
    languageClient,
    tables,
    () => userConfig.buildChangedAction,
  )

  def index(check: () => Unit, progress: TaskProgress): Future[Unit] =
    profiledIndexWorkspace(check, progress)

  protected def profiledIndexWorkspace(
      check: () => Unit,
      progress: TaskProgress,
  ): Future[Unit] = {
    val tracked = Future {
      timerProvider.timedThunk(
        "indexed workspace",
        onlyIf = true,
        metricName = Some("index_workspace"),
      ) {
        try indexWorkspace(check, progress)
        finally {
          indexingPromise.trySuccess(())
        }
      }
    }
    tracked.foreach { _ =>
      statusBar.addMessage(
        s"${clientConfig.icons().rocket} Indexing complete!"
      )
      if (clientConfig.initialConfig.statistics.isMemory) {
        Memory.logMemory(
          List(
            ("definition index", definitionIndex),
            ("references index", referencesProvider.index),
            ("identifier index", referencesProvider.identifierIndex.index),
            ("workspace symbol index", workspaceSymbols.inWorkspace),
            ("build targets", buildTargets),
            (
              "classpath symbol index",
              workspaceSymbols.inDependencies.packages,
            ),
          )
        )
      }
    }
    tracked
  }

  private val hasInitialIndexCompleted: ju.concurrent.atomic.AtomicBoolean =
    new ju.concurrent.atomic.AtomicBoolean(false)
  private def indexWorkspace(
      check: () => Unit,
      progress: TaskProgress,
  ): Unit = {
    fileWatcher.cancel()

    timerProvider.timedThunk(
      "reset stuff",
      clientConfig.initialConfig.statistics.isIndex,
      metricName = Some("index_workspace_reset_stuff"),
    ) {
      progress.message = "indexing setup"
      resetService()
    }
    val allBuildTargetsData = buildData()
    // If the user didn't select MBT, we still want the fallbacks to work properly
    val shouldFallbackToFileMbt =
      (indexProviders.userConfig.fallbackClasspath.isMbt || bspSession.isEmpty) &&
        !bspSession.exists(session =>
          MbtBuildServer.isMbtServer(session.main.name)
        )
    for (buildTool <- allBuildTargetsData)
      timerProvider.timedThunk(
        s"updated ${buildTool.name} build targets",
        clientConfig.initialConfig.statistics.isIndex,
        metricName = Some("index_workspace_update_build_targets"),
      ) {
        progress.message = "indexing build targets"
        val data = buildTool.data
        val importedBuild = buildTool.importedBuild
        data.reset()
        buildTargetClasses.clear()
        data.addWorkspaceBuildTargets(importedBuild.workspaceBuildTargets)
        fileChanges.addAllDirty(
          importedBuild.workspaceBuildTargets
            .getTargets()
            .map(_.getId())
            .asScala
        )
        data.addScalacOptions(
          importedBuild.scalacOptions,
          bspSession.map(_.mainConnection),
        )
        data.addJavacOptions(
          importedBuild.javacOptions,
          bspSession.map(_.mainConnection),
        )

        data.addDependencyModules(
          importedBuild.dependencyModules
        )
        if (shouldFallbackToFileMbt) {
          val build = MbtBuild.fromWorkspace(indexProviders.folder)
          data.addDependencyModules(build.asBspModules)
        }

        // For "wrapped sources", we create dedicated TargetData.MappedSource instances,
        // able to convert back and forth positions from the user-facing file to
        // the compiler-facing actual underlying source.
        for {
          item <- importedBuild.wrappedSources.getItems.asScala
          sourceItem <- item.getSources.asScala
        } {
          val path = sourceItem.getUri.toAbsolutePath
          val mappedSource =
            if (path.isScalaScript) createMappedSourceForScript(sourceItem)
            else simpleMappedSource(sourceItem)
          data.addMappedSource(path, mappedSource)
        }
        for {
          item <- importedBuild.sources.getItems.asScala
          source <- item.getSources.asScala
        } {
          data.addSourceItem(source, item.getTarget)
        }
      }
    timerProvider.timedThunk(
      "started file watcher",
      clientConfig.initialConfig.statistics.isIndex,
      metricName = Some("index_workspace_file_watcher"),
    ) {
      progress.message = "creating file watchers"
      try {
        fileWatcher.cancel()
        fileWatcher.start()
      } catch {
        // note(@tgodzik) This is needed in case of ammonite
        // where it can rarely deletes directories while we are trying to watch them
        case NonFatal(e) =>
          fileWatcher.cancel()
          scribe.warn("File watching failed, indexes will not be updated.", e)
      }
    }
    for (buildTool <- allBuildTargetsData)
      timerProvider.timedThunk(
        s"indexed workspace ${buildTool.name} sources",
        clientConfig.initialConfig.statistics.isIndex,
        metricName = Some("index_workspace_sources"),
      ) {
        progress.message = "indexing sources"
        indexWorkspaceSources(
          buildTool.data,
          progress,
          resetCompilers = false,
        )
      }
    indexProviders.restartFallbackCompilers()
    val buildTargetCompilersReady =
      if (
        bspSession.exists(session =>
          MbtBuildServer.isMbtServer(session.main.name)
        ) && userConfig.javaSymbolLoader.isTurbineClasspath
      ) {
        mbtSymbolSearch
          .recompileTurbineClasspath()
          .flatMap(_ => resetPresentationCompilers())
      } else {
        resetPresentationCompilers()
      }
    buildTargetCompilersReady.onComplete(_ =>
      initialBuildTargetsReady.trySuccess(())
    )
    timerProvider.timedThunk(
      "post update build targets stuff",
      clientConfig.initialConfig.statistics.isIndex,
      metricName = Some("index_workspace_post_update_build_targets"),
    ) {
      progress.message = "analyzing build targets"
      check()
    }
    timerProvider.timedThunk(
      "indexed library classpath",
      clientConfig.initialConfig.statistics.isIndex,
      metricName = Some("index_workspace_classpath"),
    ) {
      progress.message = "indexing classpath"
      workspaceSymbols.indexClasspath(progress)
    }
    timerProvider.timedThunk(
      "indexed workspace SemanticDBs",
      clientConfig.initialConfig.statistics.isIndex,
      metricName = Some("index_workspace_semanticdb"),
    ) {
      progress.message = "indexing semanticdbs"
      semanticDBIndexer.onTargetRoots()
    }
    var usedJars = Set.empty[AbsolutePath]
    for (buildTool <- allBuildTargetsData)
      timerProvider.timedThunk(
        s"indexed library sources for ${buildTool.name}",
        clientConfig.initialConfig.statistics.isIndex,
        metricName = Some("index_library_sources"),
      ) {
        progress.message = "indexing JDK sources"
        usedJars ++= indexJdkSources(
          buildTool.data,
          buildTool.importedBuild.dependencySources,
        )
        progress.message =
          s"indexing ${buildTool.importedBuild.dependencyModules.getItems().size()} dependencies"
        val isClasspathIndexing =
          indexProviders.clientConfig.definitionIndexStrategy().isClasspath
        val indexedDependencyModules =
          if (isClasspathIndexing)
            indexDependencyModules(
              buildTool.importedBuild.dependencyModules,
              progress,
            )
          else Set.empty[AbsolutePath]
        usedJars ++= indexedDependencyModules
        if (shouldFallbackToFileMbt) {
          val build = MbtBuild.fromWorkspace(indexProviders.folder)
          indexDependencyModules(build.asBspModules, progress)
        }
        usedJars ++= indexDependencySources(
          buildTool.data,
          buildTool.importedBuild.dependencySources,
          progress,
        )
        // If no dependency modules are found, index normal classpath jars
        if (indexedDependencyModules.isEmpty && isClasspathIndexing) {
          usedJars ++= indexClasspathJarsFallback(
            buildTool.data,
            progress,
          )
        }
        scribe.debug(s"indexed ${usedJars.size} dependency source jars")
      }

    // Schedule removal of unused toplevel symbols from cache
    if (usedJars.nonEmpty)
      sh.schedule(
        new Runnable {
          override def run(): Unit = {
            if (tables.databaseExists())
              tables.jarSymbols.deleteNotUsedTopLevels(usedJars.toArray)
          }
        },
        2,
        TimeUnit.SECONDS,
      )

    progress.message = "updating focused documents"
    focusedDocument.foreach { doc =>
      buildTargets
        .inverseSources(doc)
        .foreach(focusedDocumentBuildTarget.set)
    }

    progress.message = "updating classes"
    val targets = buildTargets.activeBuildTargetIds
    buildTargetClasses
      .rebuildIndex(targets)
      .foreach { _ =>
        refreshTestSuites()
        languageClient.refreshModel()
      }
    progress.message = ""
    if (hasInitialIndexCompleted.compareAndSet(false, true)) {
      val kind = indexProviders match {
        case _: FallbackMetalsLspService => "fallback"
        case _: ProjectMetalsLspService => "project"
        case _ => indexProviders.getClass().getSimpleName()
      }
      val folder = indexProviders.folder.toString()
      metrics.recordEvent(
        Event
          .duration(
            "first_index_workspace_since_start",
            MetalsLanguageServer.durationSinceStart(),
          )
          .withLabel("kind", kind)
          .withLabel("folder", folder)
      )
      MetalsLanguageServer.durationSinceExtensionStart().foreach { duration =>
        metrics.recordEvent(
          Event
            .duration(
              "first_index_workspace_since_extension_start",
              duration,
            )
            .withLabel("kind", kind)
            .withLabel("folder", folder)
        )
      }
    }

  }

  /*
    sourceItem tells us how the user-facing sources (typically, an *.sc file)
    gets wrapped (to a .scala file), so that scalac can compile it fine.

    sourceItem.getTopWrapper needs to be added before the content of the user-facing
    code, and sourceItem.getBottomWrapper needs to be added after it.

    In the case of Scala CLI, these typically look like, for a file named foo/hello.sc:

        package foo
        object hello {

    at the top, and at the bottom:

          def args = hello_sc.args$
        }
        object hello_sc {
          private var args$opt = Option.empty[Array[String]]
          def args$ = args$opt.getOrElse(sys.error("No arguments passed to this script"))
          def main(args: Array[String]): Unit = {
            args$opt = Some(args)
            hello
          }
        }

      Here, we see that this puts the file in a package named 'foo', and this adds a method
      called 'args', that users can call from their code (alongside with an object hello_sc
      with a main class, that doesn't matter much from Metals here).

      The toScala and fromScala methods below adjust positions, because of the code
      added at the top that shifts lines.

      mappedSource allows to wrap things on-the-fly, to pass not-yet-saved code to
      the interactive compiler.
   */
  private def createMappedSourceForScript(sourceItem: WrappedSourceItem) = {
    val generatedPath = sourceItem.getGeneratedUri.toAbsolutePath
    val topWrapperLineCount = sourceItem.getTopWrapper.count(_ == '\n')
    val toScala: Position => Position =
      scPos =>
        new Position(
          topWrapperLineCount + scPos.getLine,
          scPos.getCharacter,
        )
    val fromScala: LineColumn => LineColumn = { case (line, column) =>
      (line - topWrapperLineCount, column)
    }

    new TargetData.MappedSource {
      def path = generatedPath
      def update(
          content: String
      ): (Input.VirtualFile, Position => Position, AdjustLspData) = {
        val wrappedFilePath =
          generatedPath.toNIO.toString.stripSuffix(".scala") + ".sc.scala"

        val originalUri = sourceItem.getUri

        def adjustUri(uri: String): String = {
          val normalizedUri = uri.toAbsolutePath.toNIO.toString
          if (normalizedUri == wrappedFilePath) {
            originalUri
          } else {
            uri
          }
        }

        val adjustLspData =
          AdjustedLspData.create(fromScala, adjustUri = adjustUri)
        val updatedContent =
          sourceItem.getTopWrapper + content + sourceItem.getBottomWrapper
        (
          Input.VirtualFile(
            wrappedFilePath,
            updatedContent,
          ),
          toScala,
          adjustLspData,
        )
      }
      override def lineForServer(line: Int): Option[Int] =
        Some(line + topWrapperLineCount)
      override def lineForClient(line: Int): Option[Int] =
        Some(line - topWrapperLineCount)
    }
  }

  def simpleMappedSource(
      sourceItem: WrappedSourceItem
  ): TargetData.MappedSource = {
    val generatedPath = sourceItem.getGeneratedUri.toAbsolutePath

    new TargetData.MappedSource {
      def path = generatedPath
      def update(
          content: String
      ): (Input.VirtualFile, Position => Position, AdjustLspData) = {
        val actualContent = generatedPath.readTextOpt.getOrElse(content)
        (
          Input.VirtualFile(generatedPath.toString(), actualContent),
          identity,
          AdjustedLspData.default,
        )
      }
      override def lineForServer(line: Int): Option[Int] = Some(line)
      override def lineForClient(line: Int): Option[Int] = Some(line)
    }
  }

  def indexWorkspaceSources(
      data: Seq[TargetData],
      progress: TaskProgress = TaskProgress.empty,
      resetCompilers: Boolean = true,
  ): Unit = {
    for (data0 <- data.iterator)
      indexWorkspaceSources(data0, progress, resetCompilers = false)
    if (resetCompilers) resetPresentationCompilers()
  }
  def indexWorkspaceSources(
      data: TargetData,
      progress: TaskProgress,
      resetCompilers: Boolean,
  ): Unit = {
    case class SourceToIndex(
        source: AbsolutePath,
        sourceItem: AbsolutePath,
        targets: Iterable[b.BuildTargetIdentifier],
    )
    val sourcesToIndex = mutable.ArrayBuffer.empty[SourceToIndex]
    for {
      (sourceItem, targets) <- data.sourceItemsToBuildTarget
      if sourceItem.exists
      source <- sourceItem.listRecursiveOrJar
      if isIndexedSource(source)
    } {
      targets.asScala.foreach { target =>
        data.linkSourceFile(target, source)
      }
      sourcesToIndex += SourceToIndex(source, sourceItem, targets.asScala)
    }
    // at this point we have all sources for each build target, so presentation compilers should
    // restart to pick up the correct sourcepath. We don't need to wait for the actual
    // indexing to finish since they don't impact how the presentation compiler works
    if (resetCompilers) resetPresentationCompilers()

    val threadPool = new ForkJoinPool(
      Runtime.getRuntime().availableProcessors() match {
        case 1 => 1
        case f => f / 2
      }
    )
    try {
      val parSourcesToIndex = sourcesToIndex.toSeq.par
      progress.message = s"indexing ${parSourcesToIndex.length} sources"
      parSourcesToIndex.tasksupport = new ForkJoinTaskSupport(threadPool)
      parSourcesToIndex.foreach(f =>
        indexSourceFile(
          f.source,
          Some(f.sourceItem),
          f.targets.headOption,
          Seq(data),
          updateDocumentKeys = false,
        )
      )
    } finally threadPool.shutdown()
    // Update document keys once after all sources have been indexed
    mbtSymbolSearch.updateDocumentKeys()
  }

  private def indexDependencyModules(
      dependencyModules: b.DependencyModulesResult,
      progress: TaskProgress,
  ): Set[AbsolutePath] = {
    val usedJars = mutable.HashSet.empty[AbsolutePath]
    val isVisited = new ju.HashSet[AbsolutePath]()
    for {
      item <- dependencyModules.getItems.asScala
      module <- Option(item.getModules()).toList.flatMap(_.asScala.iterator)
      maven <- module.asMavenDependencyModule
      jar <- maven.getArtifacts().asScala.collectFirst {
        case a if a.getClassifier() == null => a.getUri().asURItoAbsolutePath
      }
      if jar.isJar && !isVisited.contains(jar)
    } {
      progress.progress = progress.progress + 1
      isVisited.add(jar)
      usedJars += jar
      val sources = maven.getArtifacts().asScala.collectFirst {
        case a if a.getClassifier() == "sources" =>
          a.getUri().asURItoAbsolutePath
      }
      val coordinates = MavenCoordinates(
        maven.getOrganization(),
        maven.getName(),
        maven.getVersion(),
      )
      val dependencyModule = DependencyModule(coordinates, jar, sources)
      val dialect = buildTargets
        .scalaTarget(item.getTarget)
        .map(scalaTarget =>
          ScalaVersions.dialectForScalaVersion(
            scalaTarget.scalaVersion,
            includeSource3 = true,
          )
        )
        .getOrElse(Scala213)
      definitionIndex.addDependencyModule(dependencyModule, dialect)
    }
    usedJars.toSet
  }

  /**
   * Index classpath jars if none are included in the dependency modules
   */
  private def indexClasspathJarsFallback(
      data: TargetData,
      progress: TaskProgress,
  ): Set[AbsolutePath] = {
    val usedJars = mutable.HashSet.empty[AbsolutePath]
    val isVisited = new ju.HashSet[AbsolutePath]()
    scribe.info("Dependency modules empty, falling back to classpath jars")
    for {
      targetId <- data.allBuildTargetIds
      jars <- data.targetJarClasspath(targetId).toList
      jar <- jars
      if jar.isJar && !isVisited.contains(jar)
    } {
      progress.progress = progress.progress + 1
      isVisited.add(jar)
      usedJars += jar

      val sourcesJarName = jar.filename.stripSuffix(".jar") + "-sources.jar"
      val sources = data.sourceJarNameToJarFile.get(sourcesJarName)

      if (sources.isEmpty) {
        scribe.warn(s"sources jar not found for $jar")
      }

      val jarName = jar.filename.stripSuffix(".jar")
      // coordinates are not used anywhere currently in definitionIndex
      val coordinates = MavenCoordinates("unknown", jarName, "unknown")

      val dependencyModule = DependencyModule(coordinates, jar, sources)
      val dialect = buildTargets
        .scalaTarget(targetId)
        .map(scalaTarget =>
          ScalaVersions.dialectForScalaVersion(
            scalaTarget.scalaVersion,
            includeSource3 = true,
          )
        )
        .getOrElse(Scala213)
      definitionIndex.addDependencyModule(dependencyModule, dialect)
    }
    usedJars.toSet
  }

  private def processDependencyPath(
      path: AbsolutePath,
      target: b.BuildTargetIdentifier,
      usedJars: mutable.HashSet[AbsolutePath],
      sourceUri: String,
  ): (Int, Int) = {
    var cacheHits = 0
    var cacheMisses = 0
    try {
      if (!path.exists) {
        scribe.warn(s"dependency missing at absolute path: $path")
      } else if (path.isJar) {
        if (
          !indexProviders.clientConfig.definitionIndexStrategy().isClasspath
        ) {
          usedJars += path
          if (addSourceJarSymbols(path)) cacheHits += 1
          else cacheMisses += 1
        }
      } else if (path.isDirectory) {
        val dialect = buildTargets
          .scalaTarget(target)
          .map(scalaTarget =>
            ScalaVersions.dialectForScalaVersion(
              scalaTarget.scalaVersion,
              includeSource3 = true,
            )
          )
          .getOrElse(Scala213)

        definitionIndex.addSourceDirectory(path, dialect)
      } else {
        scribe.warn(s"unexpected dependency: $path")
      }
    } catch {
      case NonFatal(e) =>
        scribe.error(s"error processing $sourceUri", e)
    }
    (cacheHits, cacheMisses)
  }

  private def indexDependencySources(
      data: TargetData,
      dependencySources: b.DependencySourcesResult,
      progress: TaskProgress,
  ): Set[AbsolutePath] = {
    // Track used Jars so that we can
    // remove cached symbols from Jars
    // that are not used
    val usedJars = mutable.HashSet.empty[AbsolutePath]
    // The same sources are usually repeated in many targets, so only keep data
    // for the unique ones.
    val visitedPaths = mutable.HashMap.empty[String, AbsolutePath]
    var cacheHits = 0
    var cacheMisses = 0

    for {
      item <- dependencySources.getItems.asScala
      sources <- Option(item.getSources)
      sourceUri <- sources.asScala
    } {
      val isFirstVisit = !visitedPaths.contains(sourceUri)
      val path =
        visitedPaths.getOrElseUpdate(sourceUri, sourceUri.toAbsolutePath)
      data.addDependencySource(path, item.getTarget)
      if (isFirstVisit) {
        progress.progress = progress.progress + 1
        val (hits, misses) =
          processDependencyPath(path, item.getTarget, usedJars, sourceUri)
        cacheHits += hits
        cacheMisses += misses
      }
    }
    metrics.recordEvent(
      new Event()
        .withLabel("name", "index_library_sources_count")
        .withLabel("cacheHits", cacheHits.toString)
        .withLabel("cacheMisses", cacheMisses.toString)
    )
    if (clientConfig.initialConfig.statistics.isIndex)
      scribe.info(
        s"index library sources: cacheHits: $cacheHits, cacheMisses: $cacheMisses"
      )
    usedJars.toSet
  }

  private def indexJdkSources(
      data: TargetData,
      dependencySources: b.DependencySourcesResult,
  ): Set[AbsolutePath] = {
    // Track used Jars so that we can
    // remove cached symbols from Jars
    // that are not used
    val usedJars = mutable.HashSet.empty[AbsolutePath]
    val jdkSources = JdkSources(userConfig.javaHome)
    jdkSources match {
      case Right(zip) =>
        scribe.debug(s"Indexing JDK sources from $zip")
        usedJars += zip
        val dialect = ScalaVersions.dialectForDependencyJar(zip, buildTargets)
        sharedIndices.jvmTypeHierarchy.getTypeHierarchy(zip) match {
          case Some(overrides) =>
            definitionIndex.addIndexedSourceJar(zip, Nil, dialect)
            implementationProvider.addTypeHierarchyElements(overrides)
          case None =>
            val (_, overrides, _) = indexJar(zip, dialect)
            sharedIndices.jvmTypeHierarchy.addTypeHierarchyInfo(
              zip,
              overrides,
            )
        }
      case Left(notFound) =>
        val candidates = notFound.candidates.mkString(", ")
        scribe.warn(
          s"Could not find java sources in $candidates. Java symbols will not be available."
        )
    }
    for {
      item <- dependencySources.getItems.asScala
    } {
      jdkSources.foreach { source =>
        data.addDependencySource(source, item.getTarget)
      }
    }
    usedJars.toSet
  }

  // NOTE: The indexing happens synchronously, the returned value can be awaited
  // on if you want the Turbine classpath compilation to complete. That
  // compilation is async because uses BatchedFunction.
  private def indexSourceFile(
      source: AbsolutePath,
      sourceItem: Option[AbsolutePath],
      targetOpt: Option[b.BuildTargetIdentifier],
      data: Seq[TargetData],
      updateDocumentKeys: Boolean = true,
  ): BackgroundJob = {
    val job =
      try {
        val sourceToIndex0 =
          sourceMapper.mappedTo(source).getOrElse(source)
        if (sourceToIndex0.exists) {
          if (source.isKotlinFilename)
            embedded.prefetchKotlinPresentationCompiler()
          val dialect = {
            val scalaVersion =
              targetOpt
                .flatMap(id =>
                  data.iterator
                    .flatMap(_.buildTargetInfo.get(id).iterator)
                    .find(_ => true)
                    .flatMap(_.asScalaBuildTarget)
                )
                .map(_.getScalaVersion())
                .getOrElse(
                  scalaVersionSelector.fallbackScalaVersion()
                )
            ScalaVersions.dialectForScalaVersion(
              scalaVersion,
              includeSource3 = true,
            )
          }
          val reluri = source.toIdeallyRelativeURI(sourceItem)
          val input = sourceToIndex0.toInput
          val symbols = ArrayBuffer.empty[WorkspaceSymbolInformation]
          val methodSymbols = ArrayBuffer.empty[WorkspaceSymbolInformation]
          val allSymbols = ArrayBuffer.empty[WorkspaceSymbolInformation]
          val references = mutable.Buffer.empty[String]
          def onDefinition(defn: SemanticdbDefinition): Unit = {
            val occ = defn.occ
            val info = defn.info
            val owner = defn.owner
            if (occ.role.isReference) {
              references += occ.symbol
              return
            }
            // A Kotlin JVM facade symbol is only for go to definition from
            // Java and Scala: symbol search lists the package-owned symbol.
            val isSearchable =
              !(source.isKotlinFilename && KotlinMtags.isJvmFacade(info))
            if (isSearchable) {
              allSymbols += WorkspaceSymbolInformation(
                info.symbol,
                info.kind,
                occ.range.fold(
                  new l.Range(new l.Position(0, 0), new l.Position(0, 0))
                )(_.toLsp),
              )
              if (info.isExtension) {
                occ.range.foreach { range =>
                  methodSymbols += WorkspaceSymbolInformation(
                    info.symbol,
                    info.kind,
                    range.toLsp,
                  )
                }
              } else {
                if (info.kind.isRelevantKind) {
                  occ.range.foreach { range =>
                    symbols += WorkspaceSymbolInformation(
                      info.symbol,
                      info.kind,
                      range.toLsp,
                    )
                  }
                }
              }
            }
            if (
              sourceItem.isDefined &&
              !info.symbol.isPackage &&
              (owner.isPackage || source.isScalaScript)
            ) {
              definitionIndex.addToplevelSymbol(
                reluri,
                source,
                info.symbol,
                dialect,
              )
            }
          }

          val optMtags = SemanticdbDefinition.foreachWithReturnMtags(
            indexProviders.mtags,
            input,
            dialect,
            includeMembers = true,
            collectIdentifiers = true,
            includeJvmFacade = true,
          )(onDefinition)

          optMtags
            .map(_.allIdentifiers)
            .filter(_.nonEmpty)
            .foreach(identifiers =>
              referencesProvider.addIdentifiers(source, identifiers)
            )
          workspaceSymbols.didChange(source, symbols.toSeq, methodSymbols.toSeq)
          val future = mbtSymbolSearch.onDidChangeSymbols(
            OnDidChangeSymbolsParams(
              source,
              input,
              allSymbols,
              references,
              methodSymbols.toSeq,
              optMtags.fold(Nil: MtagsIndexer.AllOverrides)(_.overrides()),
              updateDocumentKeys,
            )
          )

          // Since the `symbols` here are toplevel symbols,
          // we cannot use `symbols` for expiring the cache for all symbols in the source.
          symbolDocs.expireSymbolDefinition(sourceToIndex0, dialect)
          future
        } else {
          Future.unit
        }
      } catch {
        case NonFatal(e) =>
          scribe.error(source.toString(), e)
          Future.unit
      }

    BackgroundJob(job)
  }

  /**
   * Add top level Scala symbols from source JAR into symbol index
   * Uses H2 cache for symbols
   *
   * @param path JAR path
   * @return true if symbols were found in cache, false if jar was indexed
   */
  private def addSourceJarSymbols(path: AbsolutePath): Boolean = {
    val dialect = ScalaVersions.dialectForDependencyJar(path, buildTargets)
    tables.jarSymbols.getTopLevels(path) match {
      case Some(toplevels) =>
        tables.jarSymbols.getTypeHierarchy(path) match {
          case Some(overrides) =>
            definitionIndex.addIndexedSourceJar(path, toplevels, dialect)
            implementationProvider.addTypeHierarchyElements(overrides)
            tables.jarSymbols.getToplevelMembers(path) match {
              case Some(toplevelMembersMap) =>
                workspaceSymbols.addToplevelMembers(toplevelMembersMap)
              case None =>
                val (_, _, toplevelMembers) =
                  indexJar(path, dialect, reindex = true)
                if (toplevelMembers.nonEmpty) {
                  tables.jarSymbols.addToplevelMembersInfo(
                    path,
                    toplevelMembers,
                  )
                }
            }
          case None =>
            scribe.debug(s"Indexing source jar $path")
            val (_, overrides, toplevelMembers) =
              indexJar(path, dialect, reindex = true)

            tables.jarSymbols.addTypeHierarchyInfo(path, overrides)
            if (toplevelMembers.nonEmpty) {
              tables.jarSymbols.addToplevelMembersInfo(path, toplevelMembers)
            }
        }
        true
      case None =>
        scribe.debug(s"Indexing source jar $path")
        val (toplevels, overrides, toplevelMembers) = indexJar(path, dialect)
        tables.jarSymbols.putJarIndexingInfo(
          path,
          toplevels,
          overrides,
          toplevelMembers,
        )
        false
    }
  }

  private def indexJar(
      path: AbsolutePath,
      dialect: Dialect,
      reindex: Boolean = false,
  ) = {
    val indexResult = definitionIndex.addSourceJar(path, dialect, reindex)
    val toplevels = indexResult.flatMap {
      case IndexingResult(path, toplevels, _, _) =>
        toplevels.map((_, path))
    }
    val overrides = indexResult.flatMap {
      case IndexingResult(path, _, list, _) =>
        list.flatMap { (symbol, overridden) =>
          overridden.map((path, symbol, _))
        }
    }
    val toplevelMembersMap = indexResult.collect {
      case IndexingResult(path, _, _, toplevelMembers)
          if toplevelMembers.nonEmpty =>
        path -> toplevelMembers
    }.toMap
    implementationProvider.addTypeHierarchyElements(overrides)
    workspaceSymbols.addToplevelMembers(toplevelMembersMap)
    (toplevels, overrides, toplevelMembersMap)
  }

  // The same files are indexed at startup and after a change.
  private def isIndexedSource(path: AbsolutePath): Boolean =
    path.isScalaOrJava || path.isKotlinFilename

  // NOTE: this is largely a blocking non-async method. It returns a
  // Future[Unit] to let tests await on the recompilation of the Turbine
  // classpath for Java source file changes. You can ignore the Future
  // and rely on the reindexing to be
  def reindexWorkspaceSources(
      paths: Seq[AbsolutePath]
  ): BackgroundJob = {
    val data = buildData().map(_.data)
    val futures = for {
      path <- paths.iterator
      if isIndexedSource(path)
    } yield {
      indexSourceFile(
        path,
        buildTargets.inverseSourceItem(path),
        None,
        data,
      ).job
    }
    BackgroundJob(Future.sequence(futures.toSeq).ignoreValue)
  }
}

object Indexer {
  final case class BackgroundJob(job: Future[Unit])
  object BackgroundJob {
    def empty: BackgroundJob = BackgroundJob(Future.unit)
  }
  final case class BuildTool(
      name: String,
      data: TargetData,
      importedBuild: ImportedBuild,
  )
}
