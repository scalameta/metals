package scala.meta.internal.metals.mbt

import java.nio.file.Files
import java.nio.file.Path
import java.util as ju
import java.util.Optional
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import javax.tools.JavaFileManager
import javax.tools.JavaFileObject
import javax.tools.StandardJavaFileManager

import scala.collection.concurrent.TrieMap
import scala.collection.parallel.mutable.ParArray
import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.concurrent.duration.FiniteDuration
import scala.util.control.NonFatal

import scala.meta.internal.jdk.CollectionConverters.*
import scala.meta.internal.metals.BatchedFunction
import scala.meta.internal.metals.PcQueryContext
import scala.meta.internal.metals.ReportContext
import scala.meta.internal.metals.Sleeper
import scala.meta.internal.metals.config.TurbineRecompileDelayConfig
import scala.meta.pc.ProgressBars
import scala.meta.pc.SemanticdbCompilationUnit

import com.google.common.collect.ImmutableList
import com.google.common.collect.ImmutableMap
import com.google.common.collect.ImmutableSet
import com.google.turbine.binder.Binder
import com.google.turbine.binder.ClassPath
import com.google.turbine.binder.ClassPathBinder
import com.google.turbine.binder.JimageClassBinder
import com.google.turbine.binder.Processing
import com.google.turbine.binder.sym.ClassSymbol
import com.google.turbine.diag.SourceFile
import com.google.turbine.diag.TurbineLog
import com.google.turbine.lower.Lower
import com.google.turbine.parse.Parser
import com.google.turbine.tree.Tree

object TurbineCompiler {

  val emptyResult: TurbineCompileResult = TurbineCompileResult(
    ClassPathBinder.bindClasspath(List.empty.asJava),
    Lower.Lowered.create(ImmutableMap.of(), ImmutableSet.of()),
  )

  def compileClassfiles[T](
      toParse: ParArray[T],
      toSourceFile: T => Seq[SourceFile],
      classpath: Seq[Path],
      progressBars: ProgressBars,
      scalaClasses: () => Iterable[ScalaHeaderClass] = () => Nil,
  )(using ReportContext): TurbineCompileResult = {
    val bar =
      progressBars.start(new ProgressBars.StartProgressBarParams("Outlining"))
    try {
      val units = parseInputs(toParse, toSourceFile)
      compileClassfilesInternal(units, classpath, scalaClasses())
    } catch {
      case NonFatal(e) =>
        PcQueryContext(None, () => classpath.mkString("\n"))
          .report("turbine-file-manager-error", e, "")
        emptyResult
    } finally {
      progressBars.end(bar)
    }
  }

  private def parseInputs[T](
      inputs: ParArray[T],
      toSourceFile: T => Seq[SourceFile],
  ): ImmutableList[Tree.CompUnit] = {
    val result = new ConcurrentLinkedQueue[Tree.CompUnit]()
    inputs.foreach { input =>
      try {
        // An empty result means the entry doesn't exist or isn't Java-related.
        toSourceFile(input).foreach { source =>
          result.add(Parser.parse(source))
        }
      } catch {
        case NonFatal(_) =>
        // Silently ignore parse errors, they're very noisy
      }
    }
    ImmutableList.copyOf(result)
  }

  private def compileClassfilesInternal(
      units: ImmutableList[Tree.CompUnit],
      classpath: Seq[Path],
      scalaClasses: Iterable[ScalaHeaderClass],
  ): TurbineCompileResult = {
    val log = new TurbineLog()
    val boundClasspath =
      ClassPathBinder.bindClasspath(validClasspaths(classpath).asJava)
    val result = Binder.bind(
      log,
      units,
      new ScalaHeaderClassPath(boundClasspath, scalaClasses),
      Processing.ProcessorInfo.empty(),
      JimageClassBinder.bindDefault(),
      Optional.empty(),
    )
    val lowered = Lower.lowerAll(
      Lower.LowerOptions.createDefault(),
      result.units(),
      result.modules(),
      result.classPathEnv(),
    )
    TurbineCompileResult(boundClasspath, lowered)
  }
  private[mbt] def validClasspaths(classpath: Seq[Path]): Seq[Path] = {
    classpath.filter(isJarFile)
  }
  private[mbt] def isJarFile(path: Path): Boolean = {
    Files.isRegularFile(path) &&
    path.getFileName().toString().endsWith(".jar")
  }
}

private case class SourcepathJavaFileObject(
    javaFileObject: JavaFileObject,
    isCompiled: AtomicBoolean = new AtomicBoolean(false),
    isDeleted: AtomicBoolean = new AtomicBoolean(false),
)

class TurbineCompiler[T](
    allCompilationUnits: () => ParArray[T],
    parseUnit: T => Seq[SourceFile],
    classpath: () => Seq[Path],
    progressBars: ProgressBars,
    turbineRecompileDelay: () => TurbineRecompileDelayConfig,
    listProtoJavaOutlinesForPackage: String => Iterator[JavaFileObject],
    listScalaJavaOutlinesForPackage: String => List[VirtualTextDocument],
    scalaClasses: () => Iterable[ScalaHeaderClass],
    sleeper: Sleeper,
    onIndexingDone: () => Unit,
    onNewProjectClasspath: ClassPath => Unit,
    turbineCache: Option[TurbineCache] = None,
    getDirtyJavaFiles: () => Seq[(String, JavaFileObject)] = () => Seq.empty,
)(using ExecutionContext, ReportContext) {
  private val sourcepathByPackageName =
    TrieMap.empty[String, ju.concurrent.ConcurrentLinkedDeque[
      SourcepathJavaFileObject
    ]]
  // Binary names of classes that have been deleted but not yet recompiled.
  // These are excluded from CLASS_PATH listing until the next turbine compile
  // removes them from the compiled output.
  private val deletedBinaryNames = ju.Collections.newSetFromMap(
    new ju.concurrent.ConcurrentHashMap[String, java.lang.Boolean]()
  )
  private def sourcepathSources(): Seq[SourcepathJavaFileObject] = {
    for {
      (_, deque) <- sourcepathByPackageName.iterator
      sourcepathJavaFileObject <- deque.asScala.iterator
    } yield sourcepathJavaFileObject
  }.toSeq
  private def debounceDelay: FiniteDuration = turbineRecompileDelay().duration
  // When delay is >= 1 hour, consider turbine recompilation effectively disabled.
  // In this mode, we rely entirely on SOURCE_PATH fallback for updated sources.
  private def isRecompilationDisabled: Boolean =
    debounceDelay.toMillis >= 3600000

  var result = TurbineCompiler.emptyResult

  private val isFirstCompile = new AtomicBoolean(true)
  private val doCompile =
    BatchedFunction.fromFuture[Unit, TurbineCompileResult](
      _ => {
        // If recompilation is disabled, return immediately without waiting.
        // This allows SOURCE_PATH fallback to handle all updates.
        if (isRecompilationDisabled) {
          Future.successful(result)
        } else {
          val toCompile = sourcepathSources()
          for {
            _ <- sleeper.sleep(debounceDelay)
          } yield {
            val result = doCompileNow()
            toCompile.foreach(_.isCompiled.set(true))
            result
          }
        }
      },
      "turbine-compile",
    )
  private def cleanup(): Unit = {
    sourcepathByPackageName.valuesIterator.foreach(
      _.removeIf(_.isCompiled.get())
    )
  }

  /**
   * Attempts to load compilation results from cache.
   * Should be called during initialization before any compilation.
   *
   * @return true if cache was loaded successfully, false otherwise
   */
  def loadFromCache(classpathPaths: Seq[Path]): Option[TurbineCompileResult] = {
    turbineCache match {
      case Some(cache) =>
        cache.readCache(classpathPaths) match {
          case Some(cachedResult) =>
            scribe.info(
              s"Loaded turbine cache with ${cachedResult.lowered.symbols().size()} symbols"
            )
            Some(cachedResult)
          case None =>
            None
        }
      case None =>
        None
    }
  }

  def doCompileNow(): TurbineCompileResult = synchronized {

    def compile() = {
      result = TurbineCompiler.compileClassfiles(
        allCompilationUnits(),
        parseUnit,
        classpath(),
        progressBars,
        scalaClasses,
      )
      cleanup()
      // Clear deleted binary names after recompile - they are no longer in the compiled output
      deletedBinaryNames.clear()
      // Write to cache after successful compilation
      turbineCache.foreach(_.writeCache(result))
    }

    if (isFirstCompile.getAndSet(false)) {
      loadFromCache(TurbineCompiler.validClasspaths(classpath())) match {
        case Some(cachedResult) =>
          result = cachedResult
          // Add dirty files to sourcepath so they take precedence over cached classes
          addDirtyFilesToSourcepath()
          // The cache might come from uncommitted changes that are gone now, so
          // it's only used until the first compile.
          scheduleCompile()
        case None =>
          compile()
      }
    } else {
      compile()
    }
    onIndexingDone()
    result
  }

  /**
   * Called when a file is deleted. Tracks the binary names of the deleted classes
   * so they can be excluded from CLASS_PATH listing until the next turbine recompile.
   * Also soft-deletes the file from the sourcepath so it's not returned via SOURCE_PATH.
   *
   * @param binaryNames The binary names of classes defined in the deleted file
   * @param fileUri The URI of the deleted file (used to soft-delete from sourcepath)
   */
  def onDidDelete(binaryNames: Seq[String], fileUri: String): Unit = {
    binaryNames.foreach(deletedBinaryNames.add)
    // Soft-delete from sourcepath so the deleted file isn't returned via SOURCE_PATH
    sourcepathByPackageName.valuesIterator.foreach { deque =>
      deque.asScala.foreach { obj =>
        if (obj.javaFileObject.toUri().toString() == fileUri) {
          obj.isDeleted.set(true)
        }
      }
    }
  }

  /**
   * Check if a binary name has been deleted but not yet recompiled.
   */
  def isDeleted(binaryName: String): Boolean = {
    deletedBinaryNames.contains(binaryName)
  }

  def compileNow(): Future[TurbineCompileResult] = Future {
    doCompileNow()
  }

  def scheduleCompile(): Future[TurbineCompileResult] = {
    doCompile(())
  }

  def onDidChange(
      packageName: String,
      javaFileObject: JavaFileObject,
  ): Future[TurbineCompileResult] = {
    addToSourcepath(packageName, javaFileObject)
    doCompile(())
  }

  /**
   * Add dirty Java files to the sourcepath so they take precedence over cached classes.
   * This is called after loading from cache to ensure uncommitted changes are properly handled.
   */
  private def addDirtyFilesToSourcepath(): Unit = {
    val dirtyFiles = getDirtyJavaFiles()
    if (dirtyFiles.nonEmpty) {
      scribe.info(
        s"turbine: adding ${dirtyFiles.size} dirty files to sourcepath"
      )
      for ((packageName, javaFileObject) <- dirtyFiles) {
        addToSourcepath(packageName, javaFileObject)
      }
    }
  }

  private def addToSourcepath(
      packageName: String,
      javaFileObject: JavaFileObject,
  ): Unit = {
    require(
      !packageName.endsWith("/"),
      s"package name '$packageName' cannot end with '/'. It should be a javac dot-separate package name like 'com.foo'",
    )
    val deque = sourcepathByPackageName.getOrElseUpdate(
      packageName,
      new ju.concurrent.ConcurrentLinkedDeque[SourcepathJavaFileObject](),
    )
    val obj = SourcepathJavaFileObject(javaFileObject)
    // Adding and de-duplicating must be atomic. When the same file is changed
    // concurrently, each thread would otherwise remove the entry added by the
    // other one, leaving the dequeue without any entry for the file.
    deque.synchronized {
      deque.addFirst(obj)

      // Clean up duplicate entries in the dequeue for this file.
      deque.removeIf(item =>
        item.ne(obj) &&
          item.javaFileObject.getName() == obj.javaFileObject.getName()
      )
    }
  }

  def createFileManager(
      underlying: StandardJavaFileManager,
      projectClasspathJars: ju.List[Path],
  ): JavaFileManager = {
    // Global inputs need not be present in the latest Turbine result yet.
    // Keep target jars here so they remain available and take precedence over
    // stale global results. The file manager de-duplicates binary names.
    val projectClasspathEntries =
      projectClasspathJars.asScala.filter(TurbineCompiler.isJarFile)
    val projectClasspath =
      ClassPathBinder.bindClasspath(projectClasspathEntries.asJava)
    onNewProjectClasspath(projectClasspath)
    new TurbineClasspathFileManager(
      underlying,
      () => result,
      listSourcepath = packageName =>
        listCombinedSourcepath(packageName, projectClasspath),
      isDeleted,
      projectClasspath,
    )
  }

  // Combines normal Java files with on-the-fly generated Protobuf and Scala outlines.
  private def listCombinedSourcepath(
      packageName: String,
      projectClasspath: ClassPath,
  ): java.lang.Iterable[JavaFileObject] = {
    val turbineFiles = listSourcepath(packageName)
    val pkgSymbol = MbtWorkspaceSymbolProvider.packageSymbol(packageName)
    val protoFiles = listProtoJavaOutlinesForPackage(pkgSymbol).filterNot {
      case file: SemanticdbCompilationUnit =>
        val symbol = new ClassSymbol(file.binaryName().replace('.', '/'))
        projectClasspath.env().get(symbol) != null
      case _ => false
    }
    // Classfiles have precise types, so prefer them over the Scala outlines.
    val scalaFiles =
      listScalaJavaOutlinesForPackage(pkgSymbol).filterNot { file =>
        val symbol = new ClassSymbol(file.binaryName().replace('.', '/'))
        projectClasspath.env().get(symbol) != null ||
        result.classpath.env().get(symbol) != null
      }
    if (protoFiles.isEmpty && scalaFiles.isEmpty) {
      turbineFiles
    } else {
      val combined = new ju.ArrayList[JavaFileObject]()
      turbineFiles.forEach(combined.add(_))
      protoFiles.foreach(combined.add(_))
      scalaFiles.foreach(combined.add(_))
      combined
    }
  }

  private[mbt] def listSourcepath(
      packageName: String
  ): java.lang.Iterable[JavaFileObject] = {
    sourcepathByPackageName.get(packageName) match {
      case None =>
        ju.Collections.emptyList()
      case Some(deque) =>
        val isHandledFileName = new ju.HashSet[String]()
        deque.asScala.view
          .flatMap(obj =>
            if (
              // compiled files are loaded via CLASS_PATH
              obj.isCompiled.get() ||
              // soft-deleted files should not be returned
              obj.isDeleted.get() ||
              // if a file is changed multiple times within the same window then
              // we will have multiple entries in the dequeue.
              isHandledFileName.contains(obj.javaFileObject.getName())
            ) {
              None
            } else {
              isHandledFileName.add(obj.javaFileObject.getName())
              Some(obj.javaFileObject)
            }
          )
          .asJava
    }
  }
}
