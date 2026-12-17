package scala.meta.internal.metals

import java.net.URI
import java.nio.file.Path
import java.{util => ju}

import scala.collection.concurrent.TrieMap

import scala.meta.internal.metals.MetalsEnrichments._
import scala.meta.internal.mtags.Mtags
import scala.meta.internal.mtags.OnDemandSymbolIndex
import scala.meta.io.AbsolutePath
import scala.meta.pc.ContentType
import scala.meta.pc.MemberKind
import scala.meta.pc.ParentSymbols
import scala.meta.pc.SymbolDocumentation
import scala.meta.pc.SymbolSearch
import scala.meta.pc.SymbolSearch.Result
import scala.meta.pc.SymbolSearchVisitor

import org.eclipse.lsp4j.Location

class StandaloneSymbolSearch(
    workspace: AbsolutePath,
    classpath: Seq[AbsolutePath],
    sources: Seq[AbsolutePath],
    buffers: Buffers,
    scalaVersionSelector: ScalaVersionSelector,
    excludedPackages: () => ExcludedPackagesHandler,
    buildTargets: BuildTargets,
    saveSymbolFileToDisk: Boolean,
    sourceMapper: SourceMapper,
    workspaceFallback: Option[SymbolSearch] = None,
)(implicit rc: ReportContext)
    extends SymbolSearch {

  private val dependencySourceCache =
    new TrieMap[AbsolutePath, ju.List[String]]()
  private val classpathSearch =
    ClasspathSearch.fromClasspath(
      classpath.map(_.toNIO),
      excludedPackages(),
    )

  private val index = OnDemandSymbolIndex.empty()
  sources.foreach(s =>
    index.addSourceJar(
      s,
      ScalaVersions.dialectForDependencyJar(s, buildTargets),
    )
  )

  private val docs = new Docstrings(index)
  private val mtags = new Mtags()
  private val destinationProvider =
    new DestinationProvider(
      index,
      buffers,
      mtags,
      workspace,
      semanticdbsFallback = () => None,
      buildTargets,
      saveSymbolFileToDisk,
      sourceMapper,
      scalaVersionSelector,
    )

  def documentation(
      symbol: String,
      parents: ParentSymbols,
  ): ju.Optional[SymbolDocumentation] =
    documentation(symbol, parents, docstringContentType = ContentType.MARKDOWN)

  override def documentation(
      symbol: String,
      parents: ParentSymbols,
      docstringContentType: ContentType,
  ): ju.Optional[SymbolDocumentation] = {
    // `Docstrings` answers even for symbols it doesn't index, with an empty
    // docstring, so an empty one still has to try the workspace. The
    // workspace answers the same way, so only a docstring it actually has
    // may replace ours, which may still carry e.g. parameter defaults.
    val standalone =
      docs.documentation(symbol, parents, docstringContentType).asScala
    def fromWorkspace = workspaceFallback
      .flatMap(_.documentation(symbol, parents, docstringContentType).asScala)
      .filter(_.docstring.nonEmpty)
    standalone
      .filter(_.docstring.nonEmpty)
      .orElse(fromWorkspace)
      .orElse(standalone)
      .asJava
  }

  override def definition(x: String, source: URI): ju.List[Location] = {
    val sourcePath = Option(source).map(AbsolutePath.fromAbsoluteUri)
    destinationProvider
      .fromSymbol(x, sourcePath)
      .map(_.locations)
      .orElse(workspaceFallback.map(_.definition(x, source)))
      .getOrElse(ju.Collections.emptyList())
  }

  def definitionSourceToplevels(sym: String, source: URI): ju.List[String] = {
    val sourcePath = Option(source).map(AbsolutePath.fromAbsoluteUri)
    destinationProvider
      .definition(sym, sourcePath)
      .map { symDef =>
        dependencySourceCache.getOrElseUpdate(
          symDef.path,
          mtags.topLevelSymbols(symDef.path).asJava,
        )
      }
      .orElse(workspaceFallback.map(_.definitionSourceToplevels(sym, source)))
      .getOrElse(ju.Collections.emptyList())
  }

  def search(
      query: String,
      buildTargetIdentifier: String,
      visitor: SymbolSearchVisitor,
  ): Result = {
    search(query, buildTargetIdentifier, ju.Optional.empty(), visitor)
  }

  override def search(
      query: String,
      buildTargetIdentifier: String,
      kind: ju.Optional[MemberKind],
      visitor: SymbolSearchVisitor,
  ): Result = {
    val (res, _) = {
      if (kind.isPresent) (Result.COMPLETE, 0)
      else
        classpathSearch.search(WorkspaceSymbolQuery.exact(query), visitor)
    }
    workspaceFallback
      .map(_.search(query, buildTargetIdentifier, kind, visitor))
      .getOrElse(res)
  }

  def searchMethods(
      query: String,
      buildTargetIdentifier: String,
      visitor: SymbolSearchVisitor,
  ): Result = {
    workspaceFallback
      .map(_.searchMethods(query, buildTargetIdentifier, visitor))
      .getOrElse(Result.COMPLETE)
  }
}

object StandaloneSymbolSearch {
  def apply(
      scalaVersion: String,
      workspace: AbsolutePath,
      buffers: Buffers,
      scalaVersionSelector: ScalaVersionSelector,
      sources: Seq[Path],
      classpath: Seq[Path],
      excludedPackages: () => ExcludedPackagesHandler,
      userConfig: () => UserConfiguration,
      buildTargets: BuildTargets,
      saveSymbolFileToDisk: Boolean,
      sourceMapper: SourceMapper,
      workspaceFallback: Option[SymbolSearch] = None,
  )(implicit rc: ReportContext): StandaloneSymbolSearch = {
    val (sourcesWithExtras, classpathWithExtras) =
      addScalaAndJava(
        scalaVersion,
        sources.map(AbsolutePath(_)),
        classpath.map(AbsolutePath(_)),
        userConfig().javaHome,
      )

    new StandaloneSymbolSearch(
      workspace,
      classpathWithExtras,
      sourcesWithExtras,
      buffers,
      scalaVersionSelector,
      excludedPackages,
      buildTargets,
      saveSymbolFileToDisk,
      sourceMapper,
      workspaceFallback,
    )
  }

  /**
   * When creating the standalone check to see if the sources have Scala. If
   * not, we add the sources and the classpath. We also add in the JDK sources.
   *
   * @param sources the original sources that may be included.
   * @param classpath the current classpath.
   * @param javaHome possible JavaHome to get the JDK sources from.
   * @return (scalaSources, scalaClasspath)
   */
  private def addScalaAndJava(
      scalaVersion: String,
      sources: Seq[AbsolutePath],
      classpath: Seq[AbsolutePath],
      javaHome: Option[String],
  ): (Seq[AbsolutePath], Seq[AbsolutePath]) = {
    val missingScala: Boolean = {
      val libraryName =
        if (ScalaVersions.isScala3Version(scalaVersion))
          "scala-library"
        else
          "scala3-library"
      sources.filter(_.toString.contains(libraryName)).isEmpty
    }

    (missingScala, JdkSources(javaHome)) match {
      case (true, Left(_)) =>
        val (scalaSources, scalaClasspath) = getScala(scalaVersion)
        (sources ++ scalaSources, classpath ++ scalaClasspath)
      case (true, Right(absPath)) =>
        val (scalaSources, scalaClasspath) = getScala(scalaVersion)
        (
          (scalaSources :+ absPath) ++ sources,
          classpath ++ scalaClasspath,
        )
      case (false, Left(_)) => (sources, classpath)
      case (false, Right(absPath)) =>
        (sources :+ absPath, classpath)
    }
  }

  /**
   * Retrieve scala for the given version and partition sources.
   * @param scalaVersion
   * @return (scalaSources, scalaClasspath)
   */
  private def getScala(
      scalaVersion: String
  ): (Seq[AbsolutePath], Seq[AbsolutePath]) = {
    val download =
      if (ScalaVersions.isScala3Version(scalaVersion))
        Embedded.downloadScala3Sources _
      else
        Embedded.downloadScalaSources _

    download(scalaVersion).toSeq
      .map(path => AbsolutePath(path))
      .partition(_.isSourcesJar)
  }

}
