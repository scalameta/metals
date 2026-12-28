package scala.meta.internal.metals

import java.nio.file.Files
import java.nio.file.Path
import java.util as ju

import scala.annotation.tailrec
import scala.collection.concurrent.TrieMap
import scala.collection.mutable
import scala.util.control.NonFatal

import scala.meta.internal.metals.MetalsEnrichments.*
import scala.meta.internal.metals.config.UserConfiguration
import scala.meta.internal.metals.mbt.MbtWorkspaceSymbolProvider
import scala.meta.internal.metals.mbt.MbtWorkspaceSymbolSearchParams
import scala.meta.internal.mtags.GlobalSymbolIndex
import scala.meta.internal.mtags.Mtags
import scala.meta.internal.mtags.ToplevelMember
import scala.meta.internal.mtags.ToplevelMember.Kind.*
import scala.meta.internal.pc.InterruptException
import scala.meta.io.AbsolutePath
import scala.meta.pc.CancelToken
import scala.meta.pc.MemberKind
import scala.meta.pc.SymbolSearch
import scala.meta.pc.SymbolSearchVisitor

import ch.epfl.scala.bsp4j.BuildTargetIdentifier
import org.eclipse.lsp4j as l
import org.eclipse.lsp4j.jsonrpc.CancelChecker

/**
 * Implements workspace/symbol for both workspace sources and dependency classpath.
 */
final class WorkspaceSymbolProvider(
    val workspace: AbsolutePath,
    val buildTargets: BuildTargets,
    val index: GlobalSymbolIndex,
    saveClassFileToDisk: Boolean,
    userConfig: () => UserConfiguration,
    excludedPackageHandler: () => ExcludedPackagesHandler,
    bucketSize: Int = CompressedPackageIndex.DefaultBucketSize,
    classpathSearchIndexer: ClasspathSearch.Indexer =
      ClasspathSearch.Indexer.default,
    mbtWorkspaceSymbolProvider: MbtWorkspaceSymbolProvider,
    mtags: () => Mtags,
)(using ReportContext) {
  val MaxWorkspaceMatchesForShortQuery = 100
  val inWorkspace: TrieMap[Path, WorkspaceSymbolsIndex] =
    TrieMap.empty[Path, WorkspaceSymbolsIndex]

  val packages: TrieMap[BuildTargetIdentifier, TrieMap[String, PackageNode]] =
    TrieMap.empty

  // symbols for extension methods
  val inWorkspaceMethods: TrieMap[Path, Seq[WorkspaceSymbolInformation]] =
    TrieMap.empty[Path, Seq[WorkspaceSymbolInformation]]
  var inDependencies: ClasspathSearch =
    ClasspathSearch.empty

  val topLevelMembers: TrieMap[AbsolutePath, Seq[ToplevelMember]] =
    TrieMap.empty[AbsolutePath, Seq[ToplevelMember]]

  def search(
      query: String,
      fileInFocus: Option[AbsolutePath],
  ): Seq[l.SymbolInformation] = {
    search(query, () => (), fileInFocus)
  }

  def addToplevelMembers(
      toplevelMembers: Map[AbsolutePath, Seq[ToplevelMember]]
  ): Unit = {
    topLevelMembers ++= toplevelMembers
  }

  def search(
      query: String,
      token: CancelChecker,
      fileInFocus: Option[AbsolutePath],
  ): Seq[l.SymbolInformation] = {
    if (query.isEmpty) return Nil
    try {
      searchUnsafe(query, token, fileInFocus)
    } catch {
      case InterruptException() =>
        Nil
    }
  }

  def searchExactFrom(
      queryString: String,
      path: AbsolutePath,
      token: CancelToken,
      fileInFocus: Option[AbsolutePath],
  ): Seq[l.SymbolInformation] = {
    val query = WorkspaceSymbolQuery.exact(queryString)
    val visitor =
      new WorkspaceSearchVisitor(
        workspace,
        query,
        token,
        index,
        saveClassFileToDisk,
        mtags(),
        SymbolDefinitionOrdering.fromOptPath(fileInFocus),
      )
    val targetId = buildTargets.inverseSources(path)
    val _ = search(query, visitor, targetId)
    visitor.allResults().filter(_.getName() == queryString)
  }

  def search(
      query: WorkspaceSymbolQuery,
      visitor: SymbolSearchVisitor,
      target: Option[BuildTargetIdentifier],
      kind: ju.Optional[MemberKind] = ju.Optional.empty(),
  ): (SymbolSearch.Result, Int) = {
    // the mbt-based index still doesn't support buildtarget-based search
    // so we fallback to the non-mbt index for those queries.
    if (target.isEmpty && userConfig().workspaceSymbolProvider.isMBT) {
      val _ = mbtWorkspaceSymbolProvider.workspaceSymbolSearch(
        MbtWorkspaceSymbolSearchParams(
          query.query,
          target.fold("")(_.getUri),
        ),
        visitor,
      )
      val (res, inDepsCount) = inDependencies.search(query, visitor)
      (res, inDepsCount)
    } else {
      if (kind.isPresent) {
        val typeCount = workspaceToplevelSearch(query, visitor, kind)
        (SymbolSearch.Result.COMPLETE, typeCount)
      } else {
        if (kind.isPresent) {
          val typeCount = workspaceToplevelSearch(query, visitor, kind)
          (SymbolSearch.Result.COMPLETE, typeCount)
        } else {
          val workspaceCount = workspaceSearch(query, visitor, target)
          val typeCount = workspaceToplevelSearch(query, visitor, kind)
          val (res, inDepsCount) = inDependencies.search(query, visitor)
          (res, workspaceCount + inDepsCount + typeCount)
        }
      }
    }
  }

  def searchMethods(
      query: String,
      visitor: SymbolSearchVisitor,
      target: Option[BuildTargetIdentifier],
  ): SymbolSearch.Result = {
    workspaceMethodSearch(query, visitor, target)
    SymbolSearch.Result.COMPLETE
  }

  /**
   * Visit workspace packages, either of a single build target and its
   * transitive dependencies, or of every known build target when `target` is
   * `None`.
   *
   * Iterates build targets rather than `packages` keys, because package entries
   * outlive the build targets they came from, e.g. after a build reimport.
   *
   * Note that a package declared in several build targets is visited once per
   * target, so callers that search all targets have to deduplicate.
   */
  def searchWorkspacePackages(
      visitor: SymbolSearchVisitor,
      target: Option[BuildTargetIdentifier],
  ): SymbolSearch.Result = {
    def loop(packages: TrieMap[String, PackageNode], owner: String): Unit = {
      packages.foreach { (name, node) =>
        val pkg = s"$owner$name/"
        visitor.visitWorkspacePackage(pkg)
        loop(node.children, pkg)
      }
    }
    target match {
      case Some(id) =>
        buildTargets
          .buildTargetTransitiveDependencies(id)
          .foreach { dep =>
            packages.get(dep).foreach(loop(_, ""))
          }
      case None =>
        buildTargets.allBuildTargetIds.foreach { id =>
          packages.get(id).foreach(loop(_, ""))
        }
    }
    SymbolSearch.Result.COMPLETE
  }

  def indexClasspath(progress: TaskProgress = TaskProgress.empty): Unit = {
    try {
      indexClasspathUnsafe(progress)
    } catch {
      case NonFatal(e) =>
        scribe.error("failed to index classpath for workspace/symbol", e)
    }
  }

  def didRemove(path: AbsolutePath): Unit = {
    val prev = inWorkspace.remove(path.toNIO)
    buildTargets
      .inverseSources(path)
      .foreach(bti =>
        prev.foreach(wsi => removeWorkspacePackages(wsi.symbols, bti))
      )
  }

  def addWorkspacePackages(
      symbols: Seq[WorkspaceSymbolInformation],
      buildTargetIdentifier: BuildTargetIdentifier,
  ): Unit = {
    val toAdd = symbols.map(_.symbol.split("/").dropRight(1)).distinct
    @tailrec
    def loop(
        current: Seq[String],
        packages: TrieMap[String, PackageNode],
    ): Unit = {
      current match {
        case Nil =>
        case head :: next =>
          val pkg = packages.getOrElseUpdate(head, PackageNode())
          pkg.count += 1
          loop(next, pkg.children)
      }
    }
    toAdd.foreach(pkg =>
      loop(
        pkg.toList,
        packages.getOrElseUpdate(buildTargetIdentifier, TrieMap.empty),
      )
    )
  }

  def removeWorkspacePackages(
      symbols: Seq[WorkspaceSymbolInformation],
      buildTargetIdentifier: BuildTargetIdentifier,
  ): Unit = {
    packages.get(buildTargetIdentifier) match {
      case Some(packages) =>
        val toRemove = symbols.map(_.symbol.split("/").dropRight(1)).distinct
        @tailrec
        def loop(
            current: Seq[String],
            packages: TrieMap[String, PackageNode],
        ): Unit = {
          current match {
            case Nil =>
            case head :: next =>
              packages.get(head).foreach(_.count -= 1)
              packages.synchronized {
                if (packages.get(head).exists(_.count <= 0)) {
                  val _ = packages.remove(head)
                }
              }
              packages.get(head) match {
                case Some(pkg) => loop(next, pkg.children)
                case None =>
              }
          }
        }
        toRemove.foreach(pkg => loop(pkg.toList, packages))
      case None =>
    }
  }

  def didChange(
      source: AbsolutePath,
      symbols: Seq[WorkspaceSymbolInformation],
      methodSymbols: Seq[WorkspaceSymbolInformation],
  ): Unit = {
    val bloom = Fuzzy.bloomFilterSymbolStrings(symbols.map(_.symbol))
    val prev = inWorkspace.get(source.toNIO)
    inWorkspace(source.toNIO) = WorkspaceSymbolsIndex(bloom, symbols)

    // methodSymbols will be searched when we type `qual.x@@`
    // where we want to match by prefix-match query.
    // Do not index by bloom filter for (extension) method symbols here because
    // - currently, we don't index each prefix of the name to bloom filter, so we can't find `incr` by `i`
    //   if we index it by bloom filter and lookup against it.
    // - symbol search will take O(N), if we don't use bloom filter, but
    //   inWorkspaceMethods stores extension methods only, and the number of symbols (N) are quite limited.
    //   Therefore, we can expect symbol lookup for extension methods could be fast enough without bloom-filter.
    if (methodSymbols.nonEmpty)
      inWorkspaceMethods(source.toNIO) = methodSymbols

    buildTargets.inverseSources(source).foreach { buildTargetIdentifier =>
      prev.foreach(prev =>
        removeWorkspacePackages(prev.symbols, buildTargetIdentifier)
      )
      addWorkspacePackages(symbols, buildTargetIdentifier)
    }
  }

  def buildTargetSymbols(
      id: BuildTargetIdentifier
  ): Iterator[WorkspaceSymbolInformation] = {
    for {
      source <- buildTargets.buildTargetSources(id).iterator
      index <- inWorkspace.get(source.toNIO).iterator
      sym <- index.symbols.iterator
    } yield sym
  }

  private def indexClasspathUnsafe(progress: TaskProgress): Unit = {
    val jars = buildTargets.allWorkspaceJars.map(_.toNIO).toSeq
    progress.message = s"indexing ${jars.length} jars"
    inDependencies = classpathSearchIndexer.index(
      jars,
      excludedPackageHandler(),
      bucketSize,
    )
    scribe.debug(s"indexed ${jars.size} workspace jars")
  }

  private def workspaceMethodSearch(
      query: String,
      visitor: SymbolSearchVisitor,
      id: Option[BuildTargetIdentifier],
  ): Unit = {
    for {
      (path, symbols) <- id match {
        case None =>
          inWorkspaceMethods.iterator
        case Some(target) =>
          for {
            source <- buildTargets.buildTargetTransitiveSources(target)
            symbols <- inWorkspaceMethods.get(source.toNIO)
          } yield (source.toNIO, symbols)
      }
      isDeleted = !Files.isRegularFile(path)
      _ = if (isDeleted) inWorkspaceMethods.remove(path): Unit
      if !isDeleted
      symbol <- symbols
      if Fuzzy.matches(query, symbol.symbol)
    }
      visitor.visitWorkspaceSymbol(
        path,
        symbol.symbol,
        symbol.kind,
        symbol.range,
      )
  }

  private def workspaceToplevelSearch(
      query: WorkspaceSymbolQuery,
      visitor: SymbolSearchVisitor,
      kindFilter: ju.Optional[MemberKind],
  ): Int = {
    val excludedPackages = excludedPackageHandler()
    val all = for {
      (path, symbols) <- topLevelMembers.iterator
      symbol <- symbols
      if query.isClasspath
      if !kindFilter.isPresent || kindFilter.get() == symbol.kind.toJava
      if query.matches(symbol.symbol)
      if !excludedPackages.isExcludedPackage(symbol.symbol)
    } yield {
      visitor.visitWorkspaceSymbol(
        path.toNIO,
        symbol.symbol,
        symbol.kind.toLsp,
        symbol.range.toLsp,
      )
    }
    all.length
  }

  private def workspaceSearch(
      query: WorkspaceSymbolQuery,
      visitor: SymbolSearchVisitor,
      id: Option[BuildTargetIdentifier],
  ): Int = {
    val symbols = for {
      (path, index) <- id match {
        case None =>
          inWorkspace.iterator
        case Some(target) =>
          for {
            source <- buildTargets.buildTargetTransitiveSources(target)
            index <- inWorkspace.get(source.toNIO)
          } yield (source.toNIO, index)
      }
      if query.matches(index.bloom)
      isDeleted = !Files.isRegularFile(path)
      _ = if (isDeleted) inWorkspace.remove(path): Unit
      if !isDeleted
      symbol <- index.symbols
      if query.matches(symbol.symbol)
    } yield (path, symbol)

    val extensionSymbols = for {
      (path, methods) <- id match {
        case None =>
          inWorkspaceMethods.iterator
        case Some(target) =>
          for {
            source <- buildTargets.buildTargetTransitiveSources(target)
            methods <- inWorkspaceMethods.get(source.toNIO)
          } yield (source.toNIO, methods)
      }
      isDeleted = !Files.isRegularFile(path)
      _ = if (isDeleted) inWorkspaceMethods.remove(path): Unit
      if !isDeleted
      symbol <- methods
      if query.matches(symbol.symbol)
    } yield (path, symbol)

    val allSymbols = symbols ++ extensionSymbols

    @tailrec
    def loopSearch(count: Int): Int =
      if (
        !allSymbols.hasNext || (query.isShortQuery && count >= MaxWorkspaceMatchesForShortQuery)
      ) count
      else {
        val (path, symbol) = allSymbols.next()
        val added = visitor.visitWorkspaceSymbol(
          path,
          symbol.symbol,
          symbol.kind,
          symbol.range,
        )
        loopSearch(count + added)
      }

    loopSearch(0)
  }

  private def searchUnsafe(
      textQuery: String,
      token: CancelChecker,
      fileInFocus: Option[AbsolutePath],
  ): Seq[l.SymbolInformation] = {
    val query = WorkspaceSymbolQuery.fuzzy(textQuery)
    val visitor =
      new WorkspaceSearchVisitor(
        workspace,
        query,
        token,
        index,
        saveClassFileToDisk,
        mtags(),
        SymbolDefinitionOrdering.fromOptPath(fileInFocus),
      )
    val _ = search(query, visitor, None)
    val results = visitor.allMutableResults()
    rankResults(results)
    results.toSeq
  }

  private def rankResults(
      results: mutable.Buffer[l.SymbolInformation]
  ): Unit = {
    results.asJava.sort((a, b) => {
      val aIsProto = a.getLocation().getUri().endsWith(".proto")
      val bIsProto = b.getLocation().getUri().endsWith(".proto")

      if (aIsProto && bIsProto) {
        // Special case for Proto files so that results from `DIR/latest.proto`
        // ranks higher than ambiguous results from
        // `DIR/version_history/vX.proto`.
        a.getLocation().getUri().compareTo(b.getLocation().getUri())
      } else if (aIsProto) {
        -1 // Proto files come first
      } else if (bIsProto) {
        1 // Non-proto files come after proto
      } else {
        0 // Both non-proto, preserve relative order
      }
    })
  }

  class PreferredScalaVersionOrdering(preferredScalaVersions: Set[String])
      extends Ordering[AbsolutePath] {
    private def pathMatchesPreferred(path: AbsolutePath) =
      buildTargets
        .possibleScalaVersions(path)
        .exists(preferredScalaVersions(_))

    private def pathLength(path: AbsolutePath) =
      path.toURI.toString().length()

    override def compare(x: AbsolutePath, y: AbsolutePath): Int = {
      val xVersionMatches = pathMatchesPreferred(x)
      val yVersionMatches = pathMatchesPreferred(y)

      if (xVersionMatches && !yVersionMatches) -1
      else if (yVersionMatches && !xVersionMatches) 1
      else pathLength(x) - pathLength(y)
    }
  }

  object SymbolDefinitionOrdering {
    def fromOptPath(path: Option[AbsolutePath]): Ordering[AbsolutePath] = {
      path.toList.flatMap(buildTargets.possibleScalaVersions(_)) match {
        case Nil => DefaultSymbolDefinitionOrdering
        case preferredScalaVersions =>
          new PreferredScalaVersionOrdering(preferredScalaVersions.toSet)
      }
    }
  }

}
case class PackageNode(
    children: TrieMap[String, PackageNode] = TrieMap.empty
) {
  @volatile var count: Int = 0
}
