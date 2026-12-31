package scala.meta.internal.metals.mbt

import java.nio.file.Files
import java.time.Duration
import java.util.Collections
import java.util.LinkedHashMap as JLinkedHashMap
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeoutException

import scala.annotation.tailrec
import scala.collection.mutable
import scala.collection.mutable.Buffer
import scala.concurrent.Await
import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.concurrent.duration.DurationInt
import scala.concurrent.duration.FiniteDuration

import scala.meta.infra.Event
import scala.meta.infra.MonitoringClient
import scala.meta.internal.metals.AdjustRange
import scala.meta.internal.metals.Buffers
import scala.meta.internal.metals.BuildTargets
import scala.meta.internal.metals.Compilers
import scala.meta.internal.metals.Directories
import scala.meta.internal.metals.EmptyCancelToken
import scala.meta.internal.metals.ImplementationsResult
import scala.meta.internal.metals.MetalsEnrichments.*
import scala.meta.internal.metals.ReferencesResult
import scala.meta.internal.metals.SymbolAlternatives
import scala.meta.internal.metals.Synthetics
import scala.meta.internal.metals.TaskProgress
import scala.meta.internal.metals.Time
import scala.meta.internal.metals.Timer
import scala.meta.internal.metals.WorkDoneProgress
import scala.meta.internal.metals.clients.language.MetalsLanguageClient
import scala.meta.internal.metals.config.UserConfiguration
import scala.meta.internal.metals.doctor.DoctorReferenceIndex
import scala.meta.internal.metals.noAdjustRange
import scala.meta.internal.mtags.MD5
import scala.meta.internal.mtags.Semanticdbs
import scala.meta.internal.mtags.Symbol
import scala.meta.internal.semanticdb as s
import scala.meta.internal.semanticdb.Scala.*
import scala.meta.internal.semanticdb.Synthetic
import scala.meta.internal.semanticdb.TypeRef
import scala.meta.internal.semanticdb.XtensionSemanticdbSymbolInformation
import scala.meta.io.AbsolutePath

import org.eclipse.lsp4j as l
import org.eclipse.lsp4j.ReferenceParams
import org.eclipse.lsp4j.jsonrpc.messages.Either as JEither

class MbtReferenceProvider(
    mbt: MbtWorkspaceSymbolProvider,
    compilers: Compilers,
    buffers: Buffers,
    semanticdbs: () => Semanticdbs,
    buildTargets: BuildTargets,
    time: Time,
    languageClient: MetalsLanguageClient,
    workDoneProgress: WorkDoneProgress,
    metrics: MonitoringClient,
    workspace: AbsolutePath,
    userConfig: () => UserConfiguration,
)(using ExecutionContext) {
  private val cache = new TextDocumentCache(
    workspace.resolve(Directories.semanticdbCache),
    () => userConfig().mbt.semanticdbCacheEnabled,
    () => userConfig().mbt.semanticdbCacheMaxSize,
  )

  /** Number of indexed documents kept in memory, shown by the Doctor. */
  def indexStatistics: DoctorReferenceIndex =
    DoctorReferenceIndex(
      cache.cachedDocuments,
      userConfig().mbt.semanticdbCacheMaxSize,
      userConfig().mbt.semanticdbCacheEnabled,
    )

  // When looking for usages of a method, we don't visit supermethods from these
  // types because it would result in a ton of noisy results. This list should
  // not enumerate ad-hoc cases like `java.io.Serializable`, we should only
  // enumerate cases where it will confuse the user if they get matching
  // results. These types are automatically made parents of all classes and
  // Scala case classes so people don't even realize their type if extending,
  // for example, `scala.Product`.
  private val ignoredSuperSymbols = Set(
    "java/lang/Object#", "scala/Any#", "scala/AnyRef#", "scala/Product#",
    "scala/Serializable#",
  )

  private val groupSize = 100

  private def isMbtMode: Boolean =
    buildTargets.all.exists { target =>
      buildTargets.buildServerOf(target.getId).exists(_.isMbt)
    }

  /**
   * Groups candidate paths for indexing. In MBT mode, files are batched by a
   * fixed size. In BSP mode, files are grouped by build target so each batch uses
   * the correct per-target presentation compiler.
   */
  private def groupPathsForIndexing(
      paths: Iterable[AbsolutePath]
  ): Iterator[Seq[AbsolutePath]] =
    if (isMbtMode) paths.iterator.grouped(groupSize)
    else paths.toSeq.groupBy(buildTargets.inverseSources(_)).values.iterator

  /** Returns the length of the common path prefix between two paths. */
  private def commonPrefixLength(a: AbsolutePath, b: AbsolutePath): Int = {
    val aStr = a.toString
    val bStr = b.toString
    var i = 0
    val minLen = math.min(aStr.length, bStr.length)
    while (i < minLen && aStr.charAt(i) == bStr.charAt(i)) {
      i += 1
    }
    i
  }

  /**
   * Query MBT for possible references, filtering out proto files and sorting
   *  results by proximity to the given path.
   */
  private def sortedCandidates(
      params: MbtPossibleReferencesParams,
      path: AbsolutePath,
  ): Seq[AbsolutePath] =
    mbt
      .possibleReferences(params)
      .filterNot(_.filename.endsWith(".proto"))
      .toSeq
      .sortBy(c => -commonPrefixLength(path, c))

  // We timebox the search because the user could do "Find References" on
  // java.lang.String and get matches in ALL files, which is always going to
  // take a long time to compute. We still stream results for clients that
  // support partial results so the user should see results much faster than
  // this timeout.
  private def timeout: FiniteDuration =
    if (sys.props.contains("metals.debug")) 20.minutes
    else userConfig().mbt.referencesTimeoutSeconds.seconds

  private val protobufReferences = new MbtProtobufReferenceProvider(
    mbt,
    buffers,
    languageClient,
    time,
    groupSize,
    userConfig,
  )

  def implementations(
      params: l.TextDocumentPositionParams
  ): Future[ImplementationsResult[l.Location]] = implementations(
    params.getTextDocument.getUri.toAbsolutePath,
    params.getPosition(),
    createOutput = (location, _) => location,
  )

  def implementations[T](
      path: AbsolutePath,
      pos: l.Position,
      createOutput: (l.Location, s.SymbolInformation) => T,
  ): Future[ImplementationsResult[T]] =
    workDoneProgress.trackProgressFuture(
      "Finding implementations",
      taskProgress => {
        val timer = new Timer(time)
        Future(doImplementations(path, pos, taskProgress, createOutput)).map {
          (results, symbol) =>
            metrics.recordEvent(
              Event
                .duration("find_implementations", timer.elapsed)
                .withLanguage(path.toJLanguage)
                .withLabel("resultCount", results.results.size.toString)
                .withOptional("symbol", symbol)
            )
            results
        }
      },
    )

  private def doImplementations[T](
      path: AbsolutePath,
      pos: l.Position,
      taskProgress: TaskProgress,
      createOutput: (l.Location, s.SymbolInformation) => T,
  ): (ImplementationsResult[T], Option[String]) = {
    val timer = new Timer(time)
    val requestDoc = cache.indexSingle(path)
    val enclosingOccurrences = this.enclosingOccurrences(requestDoc, pos)
    scribe.info(
      s"implementations: found ${enclosingOccurrences.length} occurrences"
    )

    if (path.isProtoFilename) {
      protobufReferences.implementations(
        path,
        requestDoc,
        enclosingOccurrences,
        taskProgress,
        timer,
        cache.index,
        commonPrefixLength,
        createOutput,
      )
    } else {
      doScalaJavaImplementations(
        path,
        enclosingOccurrences,
        taskProgress,
        timer,
        createOutput,
      )
    }
  }

  private def doScalaJavaImplementations[T](
      path: AbsolutePath,
      enclosingOccurrences: Seq[s.SymbolOccurrence],
      taskProgress: TaskProgress,
      timer: Timer,
      createOutput: (l.Location, s.SymbolInformation) => T,
  ): (ImplementationsResult[T], Option[String]) = {
    val enclosingSymbols = enclosingOccurrences.map(_.symbol)
    val primarySymbol = enclosingSymbols.headOption
    val isOverridenSymbol = mutable.Set.from(enclosingSymbols)
    val isVisitedMethodName = mutable.Set.empty[String]
    var lastQueryRound = Set.empty[String]
    val result = mutable.ListBuffer.empty[T]
    val isVisitedURI = mutable.Set.empty[String]
    var processedCandidates = 0
    var totalCandidates = 0
    var timedOut = false

    def visitDoc(doc: s.TextDocument): Boolean = {
      def overridesOrImplements(info: s.SymbolInformation): Boolean = {
        if (
          info.language.isScala
          && (info.kind.isClass || info.kind.isTrait || info.kind.isObject)
        ) {
          info.signature match {
            case s.ClassSignature(_, parents, _, _) =>
              parents.exists {
                case TypeRef(_, symbol, _) => isOverridenSymbol(symbol)
                case _ => false
              }
            case _ => false
          }
        } else {
          info.overriddenSymbols.exists(sym => isOverridenSymbol(sym))
        }
      }

      if (isVisitedURI.contains(doc.uri)) {
        return false
      }
      isVisitedURI += doc.uri
      // prebuild occurrences map to avoid iterating over the occurrences more than once
      lazy val occurrencesForSymbol = doc.occurrences.groupBy(_.symbol)
      for {
        info <- doc.symbols.iterator
        if overridesOrImplements(info)
        occ <- occurrencesForSymbol(info.symbol).iterator
        if occ.role.isDefinition
        range <- occ.range.toList
      } {
        if (info.kind.isMethod) {
          isVisitedMethodName += info.displayName
        }
        isOverridenSymbol += occ.symbol
        result += createOutput(range.toLocation(doc.uri), info)
      }
      true
    }
    val maxDepth = 10
    @tailrec
    def loop(depth: Int): Unit = {
      if (depth > maxDepth) {
        scribe.warn(s"implementation: depth reached: $depth")
        return
      }
      val toQuery = isOverridenSymbol.toSeq.filterNot { s =>
        val sym = Symbol(s)
        if (sym.isMethod) isVisitedMethodName.contains(sym.displayName)
        else lastQueryRound.contains(s)
      }
      val candidates = sortedCandidates(
        MbtPossibleReferencesParams(implementations = toQuery),
        path,
      )

      scribe.info(s"Found ${candidates.size} candidate files for depth $depth.")
      lastQueryRound = Set.from(isOverridenSymbol)
      var didMakeProgress = false
      processedCandidates = 0
      totalCandidates = candidates.size
      val remaining = groupPathsForIndexing(candidates)
      while (remaining.hasNext && !timer.hasElapsed(timeout)) {
        val paths = remaining.next()
        for (doc <- cache.index(paths).documents) {
          val didVisit = visitDoc(doc)
          didMakeProgress = didMakeProgress || didVisit
          processedCandidates += 1
          taskProgress.update(
            processedCandidates,
            totalCandidates,
            Some(s"Processing ${doc.uri.toString.split("/").last}"),
          )
        }
      }
      timedOut = remaining.hasNext
      if (timedOut) {
        scribe.warn(
          s"Time out analyzing candidate files at $processedCandidates/${totalCandidates}."
        )
      } else if (didMakeProgress) {
        loop(depth = depth + 1)
      }
    }

    // visitDoc(requestDoc)
    loop(depth = 0)

    scribe.info(
      s"implementations: found ${result.size} implementation results in $timer"
    )

    val isIncomplete = timedOut
    (
      ImplementationsResult(
        result.toList,
        isIncomplete,
        processedCandidates,
        totalCandidates,
      ),
      primarySymbol,
    )
  }

  def enclosingOccurrences(
      queryRange: l.Position,
      path: AbsolutePath,
  ): Seq[s.SymbolOccurrence] = {
    cache
      .cached(path)
      .map(this.enclosingOccurrences(_, queryRange))
      .filter(_.exists(_.symbol.isGlobal))
      .getOrElse(
        this.enclosingOccurrences(cache.indexSingle(path), queryRange)
      )
  }

  def textDocument(
      path: AbsolutePath
  ): s.TextDocument = {
    cache.indexSingle(path)
  }

  /**
   * Find all method reference occurrences within a given range.
   * Used for outgoing calls to find all methods called within a method body.
   * Returns tuples of (referenceOccurrence, Option[definitionLocation]).
   */
  def methodReferencesInRange(
      path: AbsolutePath,
      enclosingRange: l.Range,
  ): Seq[(s.SymbolOccurrence, Option[l.Location])] = {
    // only looks at global symbols
    val doc = cache.cached(path).getOrElse(cache.indexSingle(path))
    val definitions = doc.occurrences
      .filter(occ => occ.role.isDefinition && occ.symbol.endsWith(")."))
      .flatMap(occ => occ.range.map(r => occ.symbol -> r.toLocation(doc.uri)))
      .toMap
    doc.occurrences
      .filter { occ =>
        occ.symbol.isGlobal &&
        occ.symbol.endsWith(").") &&
        occ.role.isReference &&
        occ.range.exists(range => enclosingRange.encloses(range.toLsp))
      }
      .map { occ =>
        (occ, definitions.get(occ.symbol))
      }
  }

  def references(
      params: ReferenceParams,
      findRealRange: AdjustRange = noAdjustRange,
      includeSynthetics: Synthetic => Boolean = _ => true,
      withDefinitionFallback: Option[String] = None,
  ): Future[List[ReferencesResult]] = {
    val timer = new Timer(time)
    val path = params.getTextDocument.getUri.toAbsolutePath
    val queryRange = params.getPosition()
    val requestDoc = cache.indexSingle(path)
    val semanticdbOccurrences =
      this.enclosingOccurrences(requestDoc, queryRange).map(_.symbol)
    val enclosingSymbols =
      if (semanticdbOccurrences.isEmpty) withDefinitionFallback.toSeq
      else semanticdbOccurrences
    scribe.info(
      s"references: found ${enclosingSymbols.length} occurrences"
    )
    // If all symbols are local, use compilers.references directly
    val allLocal = enclosingSymbols.forall(_.isLocal)
    val results =
      if (allLocal && requestDoc.language.isScala) {
        scribe.debug("references: all local, using compilers.references")
        compilers
          .references(params, EmptyCancelToken, findRealRange)
      } else {
        workDoneProgress.trackProgressFuture(
          "Finding references",
          taskProgress =>
            Future {
              doReferences(
                timer,
                params,
                requestDoc,
                enclosingSymbols,
                taskProgress,
                params.getContext().isIncludeDeclaration(),
                findRealRange,
                includeSynthetics,
              )
            },
        )
      }

    results.map { refs =>
      val resultCount = refs.iterator.map(_.locations.size).sum
      val sym = refs.map(_.symbol).headOption
      metrics.recordEvent(
        Event
          .duration("find_references", timer.elapsed)
          .withLanguage(path.toJLanguage)
          .withOptional("symbol", sym)
          .withLabel("resultCount", resultCount.toString)
      )
      refs
    }
  }

  private def doReferences(
      timer: Timer,
      params: ReferenceParams,
      requestDoc: s.TextDocument,
      enclosingSymbols: Seq[String],
      taskProgress: TaskProgress,
      includeDefinition: Boolean,
      findRealRange: AdjustRange,
      includeSynthetics: Synthetic => Boolean,
  ): List[ReferencesResult] = {
    val path = params.getTextDocument.getUri.toAbsolutePath
    val token = Option(params.getPartialResultToken())
    doReferences(
      timer,
      path,
      token,
      requestDoc,
      enclosingSymbols,
      taskProgress,
      includeDefinition,
      findRealRange,
      includeSynthetics,
    )
  }

  private def doReferences(
      timer: Timer,
      path: AbsolutePath,
      token: Option[JEither[String, Integer]],
      requestDoc: s.TextDocument,
      enclosingSymbols: Seq[String],
      taskProgress: TaskProgress,
      includeDefinition: Boolean,
      findRealRange: AdjustRange,
      includeSynthetics: Synthetic => Boolean,
  ): List[ReferencesResult] = {
    val superMembers = for {
      enclosing <- enclosingSymbols
      info <- requestDoc.symbols.find(_.symbol == enclosing).iterator
      isMethod = info.kind.isMethod
      isTypeMember =
        info.kind.isType && Symbol(info.symbol).owner.isType && !Symbol(
          info.symbol
        ).isToplevel
      if isMethod || isTypeMember
      canBeOverridden =
        !isMethod || (info.displayName != "<init>" && !info.isFinal)
      sym <- Option.when(canBeOverridden)(info.symbol).iterator
      overridden <- sym +: info.overriddenSymbols
      if !ignoredSuperSymbols(overridden)
    } yield overridden
    val implementationMethods =
      (findImplementations(
        timer,
        // Use maximum half of the timeout for finding implementations
        timeout.div(2),
        cache,
        superMembers,
        path,
      ) ++ superMembers).distinct
    val toQuerySymbols =
      if (implementationMethods.nonEmpty) implementationMethods
      else enclosingSymbols

    if (path.isProtoFilename) {
      return protobufReferences.references(
        path,
        timer,
        requestDoc,
        enclosingSymbols,
        toQuerySymbols,
        taskProgress,
        cache.index,
        token,
        includeDefinition,
      )
    }

    val scalaMatchingOccurrence = (for {
      symbol <- toQuerySymbols.iterator
      docAlternatives = SymbolAlternatives.referenceAlternatives(
        symbol,
        requestDoc,
      )
      alternative <- docAlternatives + symbol
    } yield alternative -> symbol).toMap
    val javaMatchingOccurrence = (for {
      symbol <- toQuerySymbols.iterator
      expanded = SymbolAlternatives.expand(Symbol(symbol))
      alternative <- expanded
    } yield alternative -> symbol).toMap
    val enclosingGlobalOccurrences =
      toQuerySymbols.filter(sym => sym.isGlobal)
    val candidatesList =
      if (enclosingGlobalOccurrences.nonEmpty) {
        val candidates = sortedCandidates(
          MbtPossibleReferencesParams(references = toQuerySymbols),
          path,
        )
        // Fallback mode with no build targets
        if (buildTargets.all.isEmpty) candidates
        else {
          val allowedBuildTargets =
            buildTargets
              .inverseSources(path)
              .toList
              .flatMap(
                buildTargets.allInverseDependencies
              )
              .toSet

          candidates.filter { candidate =>
            buildTargets
              .inverseSources(candidate)
              .exists(allowedBuildTargets.contains)
          }
        }
      } else {
        Nil
      }
    val totalCandidates = candidatesList.size
    scribe.info(
      s"references: found $totalCandidates external document candidates in $timer"
    )
    val referenceResults = toQuerySymbols.iterator
      .map(occ => occ -> Buffer.empty[l.Location])
      .toMap
    var processedCandidates = 0

    def addLocation(
        matchSymbol: String,
        symbol: String,
        range: s.Range,
        doc: s.TextDocument,
    ): Unit = {
      val adjustedRange =
        findRealRange(range, doc.text, symbol)
      for {
        realRange <- adjustedRange
        x <- referenceResults.get(matchSymbol)
      } {
        val location = realRange.toLocation(doc.uri)
        token match {
          case Some(token) =>
            languageClient.notifyProgress(
              new l.ProgressParams(token, JEither.forRight(location))
            )
          case None =>
            x += location
        }
      }
    }

    def processDoc(doc: s.TextDocument): Unit = {
      for {
        occ <- doc.occurrences
        if occ.symbol.isGlobal || doc.eq(requestDoc)
        range <- occ.range.toList
        matchSymbol <-
          if (doc.language.isScala) scalaMatchingOccurrence.get(occ.symbol)
          else javaMatchingOccurrence.get(occ.symbol)
        // Exclude definition occurrences for alternate symbols. For example, when
        // doing find-refs on a class symbol, we want usages of the class
        // constructor but not definitions of those constructors.
        if !occ.role.isDefinition || includeDefinition
      } {
        addLocation(matchSymbol, occ.symbol, range, doc)
      }

      for {
        synthetic <- doc.synthetics
        if includeSynthetics(synthetic)
        range <- synthetic.range.toList
        matchSymbol <- {
          val matchingOccurrence =
            if (doc.language.isScala) scalaMatchingOccurrence
            else javaMatchingOccurrence
          matchingOccurrence.iterator.collectFirst {
            case (sym, orig) if Synthetics.existsSymbol(synthetic)(_ == sym) =>
              orig
          }
        }.toList
      } {
        addLocation(matchSymbol, matchSymbol, range, doc)
      }
    }

    // Process the request document first
    processDoc(requestDoc)

    // Process external candidates with progress reporting
    val remaining = groupPathsForIndexing(candidatesList)
    while (remaining.hasNext && !timer.hasElapsed(timeout)) {
      val candidates = remaining.next()
      val docTimer = new Timer(time)
      val docs = cache.index(candidates).documents
      scribe.info(
        s"references: indexed ${candidates.length} candidates in $docTimer"
      )
      docs.foreach(processDoc)
      processedCandidates += candidates.length
      taskProgress.update(processedCandidates, totalCandidates)
    }
    val isIncomplete = remaining.hasNext
    if (isIncomplete) {
      scribe.warn("references timed out, returning partial results")
      taskProgress.update(
        processedCandidates,
        totalCandidates,
        Some("Time out analyzing candidate files"),
      )
    }
    val resultCount = referenceResults.valuesIterator.map(_.size).sum
    scribe.info(
      s"references: found $resultCount reference results in $timer"
    )
    val results = referenceResults.iterator.map { (symbol, locations) =>
      ReferencesResult(
        symbol,
        locations.toSeq,
        isIncomplete = isIncomplete,
        processedCandidates = processedCandidates,
        totalCandidates = totalCandidates,
      )
    }.toList
    if (isIncomplete && results.isEmpty)
      List(
        ReferencesResult(
          "",
          Nil,
          isIncomplete = true,
          processedCandidates = processedCandidates,
          totalCandidates = totalCandidates,
        )
      )
    else results
  }

  private def enclosingOccurrences(
      requestDoc: s.TextDocument,
      pos: l.Position,
  ): Seq[s.SymbolOccurrence] = {
    val enclosingOccurrencesOriginal = for {
      occ <- requestDoc.occurrences
      range <- occ.range.toList
      if range.encloses(pos)
    } yield occ
    if (enclosingOccurrencesOriginal.exists(_.role.isDefinition))
      // HACK: only show references to the definition *if* there is at least
      // one definition enclosing the range. This prevents unwanted behavior
      // where, for example, a Java enum memeber declares a symbol (the enum
      // member) and also has a synthetic reference to the class constructor
      // (which we don't want to find usages of). Ideally, semanticdb-javac
      // wouldn't emit the synthetic reference so this hack isn't needed.
      enclosingOccurrencesOriginal.filter(_.role.isDefinition)
    else enclosingOccurrencesOriginal
  }

  private def findImplementations(
      timer: Timer,
      timeout: FiniteDuration,
      cache: TextDocumentCache,
      overriddenSymbols: Seq[String],
      path: AbsolutePath,
  ): Seq[String] = {
    val candidates = sortedCandidates(
      MbtPossibleReferencesParams(implementations = overriddenSymbols),
      path,
    )
    if (candidates.isEmpty) {
      return Nil
    }
    val isOverridenSymbol = overriddenSymbols.toSet
    (for {
      paths <- groupPathsForIndexing(candidates)
      if !timer.hasElapsed(timeout)
      doc <- cache.index(paths).documents
      info <- doc.symbols.iterator
      overrideSymbol <- info.overriddenSymbols.iterator
      if isOverridenSymbol(overrideSymbol)
    } yield info.symbol).toSeq
  }

  /**
   * @param isComplete false if the document was reduced by [[GlobalTextDocument]]
   */
  private case class CachedDocument(doc: s.TextDocument, isComplete: Boolean)

  // NOTE: this cache is similar to InteractiveSemanticdbs and it makes sense to
  // extract it out to a reused class. InteractiveSemanticdbs is used in a lot
  // of places in the codebase and it doesn't support the batch indexing that
  // find-refs needs to get acceptable performance. For time being, it's fine to
  // keep this in-memory cache here. Ideally, when we build the shared
  // abstraction, it will also be powered by a persistent cache, and it's able
  // to deal with adjusting positions in stale payloads, etc.
  // When useFallbackCompiler is true, all files are indexed using the fallback
  // compiler instead of per-build-target compilers. This avoids starting many
  // presentation compilers when MBT is available and provides all sources and
  // dependencies through the fallback compiler. In BSP mode, SemanticDBs are
  // tried first and per-target presentation compilers are used as a fallback.
  private class TextDocumentCache(
      cacheDir: AbsolutePath,
      isPersistenceEnabled: () => Boolean,
      maxCacheSize: () => Int,
  ) {
    private val cache: java.util.Map[AbsolutePath, CachedDocument] =
      Collections.synchronizedMap(
        new JLinkedHashMap[AbsolutePath, CachedDocument](
          16, // initial capacity
          0.75f, // load factor
          true, // accessOrder - enables LRU ordering
        ) {
          override def removeEldestEntry(
              eldest: java.util.Map.Entry[AbsolutePath, CachedDocument]
          ): Boolean = size() > maxCacheSize()
        }
      )

    def cachedDocuments: Int = cache.size()

    private def diskCachePath(path: AbsolutePath): AbsolutePath = {
      val relativePath = path.parent.toRelative(workspace)
      val semanticdbPath = cacheDir.resolve(relativePath)
      val name = path.filename + ".semanticdb"
      semanticdbPath.resolve(name)
    }

    private def loadFromDisk(
        path: AbsolutePath,
        md5: String,
    ): Option[s.TextDocument] = {
      if (!isPersistenceEnabled()) None
      else {
        val cachePath = diskCachePath(path)
        if (cachePath.exists) {
          try {
            val bytes = Files.readAllBytes(cachePath.toNIO)
            val doc = s.TextDocument.parseFrom(bytes)
            if (doc.md5 == md5) Some(doc)
            else None
          } catch {
            case e: Exception =>
              scribe.debug(s"Failed to load cached document for $path", e)
              None
          }
        } else None
      }
    }

    private def saveToDisk(
        path: AbsolutePath,
        doc: s.TextDocument,
    ): Unit = {
      if (isPersistenceEnabled())
        try {
          val cachePath = diskCachePath(path)
          cachePath.parent.createDirectories()
          Files.write(cachePath.toNIO, doc.toByteArray)
        } catch {
          case e: Exception =>
            scribe.debug(s"Failed to save cached document for $path", e)
        }
    }

    /** Returns the full document, including all local symbols. */
    def indexSingle(path: AbsolutePath): s.TextDocument = {
      load(Seq(path), requireComplete = true).headOption.getOrElse {
        scribe.warn(s"references: no document found for $path")
        s.TextDocument()
      }
    }

    /**
     * Returns documents that might be missing data about local symbols, see
     * [[GlobalTextDocument]].
     */
    def index(paths: Seq[AbsolutePath]): s.TextDocuments =
      s.TextDocuments(documents = load(paths, requireComplete = false))

    /**
     * Returns an up to date document only if it's already in memory. It might be
     * missing data about local symbols, see [[GlobalTextDocument]].
     */
    def cached(path: AbsolutePath): Option[s.TextDocument] =
      for {
        entry <- Option(cache.get(path))
        if path.exists || buffers.contains(path)
        if entry.doc.md5 == MD5.compute(path.toInputFromBuffers(buffers).text)
      } yield entry.doc

    private def load(
        paths: Seq[AbsolutePath],
        requireComplete: Boolean,
    ): Seq[s.TextDocument] = {
      val docs = Buffer.empty[s.TextDocument]

      def remember(path: AbsolutePath, doc: s.TextDocument): Unit = {
        val loaded =
          if (requireComplete) CachedDocument(doc, isComplete = true)
          else CachedDocument(GlobalTextDocument(doc), isComplete = false)
        // A concurrent request might have already stored the complete document.
        val stored = cache.merge(
          path,
          loaded,
          (existing, loaded) =>
            if (existing.isComplete && existing.doc.md5 == loaded.doc.md5)
              existing
            else loaded,
        )
        docs += stored.doc
      }

      val pathsWithMd5 = paths.collect {
        case path if path.exists || buffers.contains(path) =>
          val input = path.toInputFromBuffers(buffers)
          val md5 = MD5.compute(input.text)
          path -> md5
      }.toMap

      val toIndex = pathsWithMd5.filter { (path, md5) =>
        Option(cache.get(path)) match {
          case Some(entry)
              if entry.doc.md5 == md5 &&
                (entry.isComplete || !requireComplete) =>
            docs += entry.doc
            false
          case _ =>
            loadFromDisk(path, md5) match {
              case Some(doc) =>
                remember(path, doc)
                false
              case None =>
                true
            }
        }
      }
      if (toIndex.isEmpty) {
        docs.toSeq
      } else {
        val needCompiler = Buffer.empty[AbsolutePath]
        for ((path, md5) <- toIndex) {
          semanticdbs().textDocument(path).toOption match {
            case Some(doc) if doc.md5 == md5 =>
              // basic semanticdb uses relative uris
              val docAdjusted = doc.withUri(path.toURI.toString)
              remember(path, docAdjusted)
              saveToDisk(path, docAdjusted)
            case _ =>
              needCompiler += path
          }
        }
        if (needCompiler.isEmpty) {
          docs.toSeq
        } else {
          def fetchDocs(maxRetries: Int): Seq[s.TextDocument] = {
            try {
              Await
                .result(
                  compilers.batchSemanticdbTextDocuments(
                    needCompiler.toSeq,
                    EmptyCancelToken,
                    // intentionally smaller than the default PC timeout of 20s
                    Duration.ofSeconds(15),
                    useFallbackCompiler = isMbtMode,
                  ),
                  timeout,
                )
                .documents
            } catch {
              case _: CancellationException if maxRetries > 0 =>
                fetchDocs(maxRetries - 1)
              case e @ (_: CancellationException | _: TimeoutException) =>
                scribe.warn(
                  s"references: indexing ${needCompiler.size} documents failed.",
                  e,
                )
                scribe.debug(s"indexed: ${needCompiler.mkString(", ")}}", e)
                Seq.empty[s.TextDocument]
            }
          }
          val result = fetchDocs(maxRetries = 3)
          result.foreach { doc =>
            doc.uri.toAbsolutePathSafe match {
              case Some(path) =>
                remember(path, doc)
                saveToDisk(path, doc)
              case None => docs += doc
            }
          }
          docs.toSeq
        }
      }
    }
  }

}

case class MbtClassImplementation(
    symbol: String,
    path: AbsolutePath,
    range: l.Range,
    info: Option[s.SymbolInformation],
)
