package scala.meta.internal.metals

import java.util.UUID
import java.util.concurrent.TimeUnit

import scala.collection.concurrent.TrieMap
import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.concurrent.duration.Duration
import scala.util.Failure
import scala.util.Success
import scala.util.Try

import scala.meta.internal.metals.MetalsEnrichments._
import scala.meta.internal.metals.clients.language.ForwardingMetalsBuildClient
import scala.meta.internal.metals.clients.language.MetalsLanguageClient
import scala.meta.internal.metals.debug.BuildTargetClasses
import scala.meta.internal.metals.utils.Timeout
import scala.meta.io.AbsolutePath

import ch.epfl.scala.bsp4j.BuildTargetIdentifier
import ch.epfl.scala.{bsp4j => b}

final class Compilations(
    buildTargets: BuildTargets,
    classes: BuildTargetClasses,
    languageClient: MetalsLanguageClient,
    refreshTestSuites: () => Unit,
    afterSuccessfulCompilation: () => Unit,
    buildtargetInFocus: () => Option[b.BuildTargetIdentifier],
    compileWorksheets: Seq[AbsolutePath] => Future[Unit],
    onStartCompilation: () => Unit,
    // a function because the build client is created after `Compilations`
    buildClient: () => ForwardingMetalsBuildClient,
    userConfiguration: () => UserConfiguration,
    downstreamTargets: PreviouslyCompiledDownsteamTargets,
    fileChanges: FileChanges,
    bestEffortEnabled: Boolean,
)(implicit ec: ExecutionContext) {
  private val compileTimeout: Timeout =
    Timeout("compile", Duration(10, TimeUnit.MINUTES))
  /*
   * A single queue for all compile requests, so that two compilations of the
   * same targets never overlap. Overlapping requests would be deduplicated by
   * Bloop and their diagnostics replayed to both, leading to duplicated
   * diagnostics in the client.
   */
  private val compileQueue =
    new BatchedFunction[
      Compilations.Request,
      Map[BuildTargetIdentifier, b.CompileResult],
    ](
      requests => {
        val (regular, other) =
          requests.partition(_.kind == Compilations.Regular)
        val targets = (downstreamTargets.transitiveTargetsOf(
          regular.map(_.target)
        ) ++ other.map(_.target)).distinct
        // full recompilation after clean can take arbitrarily long
        val timeout =
          if (requests.exists(_.kind == Compilations.Clean)) None
          else Some(compileTimeout)
        compile(timeout)(targets)
      },
      "compileQueue",
      shouldLogQueue = true,
      Some(Map.empty),
    )

  private def compileBatch(
      targets: Seq[b.BuildTargetIdentifier],
      kind: Compilations.Kind = Compilations.Regular,
  ): Future[Map[BuildTargetIdentifier, b.CompileResult]] =
    compileQueue(targets.map(Compilations.Request(_, kind)))

  private val isCompiling = TrieMap.empty[b.BuildTargetIdentifier, Boolean]
  private var lastCompile: collection.Set[b.BuildTargetIdentifier] = Set.empty

  def currentlyCompiling: Iterable[b.BuildTargetIdentifier] = isCompiling.keys
  def isCurrentlyCompiling(buildTarget: b.BuildTargetIdentifier): Boolean =
    isCompiling.contains(buildTarget)

  def previouslyCompiled: Iterable[b.BuildTargetIdentifier] = lastCompile

  def compilationFinished(
      targets: Seq[BuildTargetIdentifier],
      compileInverseDependencies: Boolean,
  ): Future[Unit] =
    if (currentlyCompiling.isEmpty) {
      Future(())
    } else if (compileInverseDependencies) {
      cascadeCompile(targets)
    } else {
      compileTargets(targets)
    }

  def compilationFinished(
      source: AbsolutePath,
      compileInverseDependencies: Boolean,
  ): Future[Unit] =
    fileChanges
      .expand(source)
      .flatMap(targets =>
        compilationFinished(targets.toSeq, compileInverseDependencies)
      )

  def compileTarget(
      target: b.BuildTargetIdentifier
  ): Future[b.CompileResult] = {
    fileChanges.willCompile(List(target))
    compileBatch(List(target)).map { results =>
      results.getOrElse(target, new b.CompileResult(b.StatusCode.CANCELLED))
    }
  }

  def compileTargets(
      targets: Seq[b.BuildTargetIdentifier]
  ): Future[Unit] = {
    fileChanges.willCompile(targets.toList)
    compileBatch(targets).ignoreValue
  }

  def compileFile(
      path: AbsolutePath,
      fingerprint: Option[Fingerprint] = None,
      assumeDidNotChange: Boolean = false,
  ): Future[b.CompileResult] = {
    def empty = new b.CompileResult(b.StatusCode.CANCELLED)
    for {
      targetOpt <- fileChanges.buildTargetToCompile(
        path,
        fingerprint,
        assumeDidNotChange,
      )
      result <- targetOpt match {
        case None => Future.successful(empty)
        case Some(target) =>
          compileBatch(List(target))
            .map(res => res.getOrElse(target, empty))
      }
      _ <- compileWorksheets(Seq(path))
    } yield result
  }

  def compileFiles(paths: Seq[(AbsolutePath, Fingerprint)]): Future[Unit] = {
    for {
      targets <- fileChanges.buildTargetsToCompile(paths, buildtargetInFocus())
      _ <- compileBatch(targets)
      _ <- compileWorksheets(paths.map(_._1))
    } yield ()
  }

  def cascadeCompile(targets: Seq[BuildTargetIdentifier]): Future[Unit] = {
    val inverseDependencyLeaves =
      targets.flatMap(buildTargets.inverseDependencyLeaves).distinct
    fileChanges.willCompile(inverseDependencyLeaves.toList)
    compileBatch(inverseDependencyLeaves, Compilations.Cascade).map(_ => ())
  }

  def cascadeCompileFiles(paths: Seq[AbsolutePath]): Future[Unit] =
    for {
      targets <- expand(paths)
      _ <- cascadeCompile(targets)
      _ <- compileWorksheets(paths)
    } yield ()

  def cancel(): Unit = {
    isCompiling.clear()
    lastCompile = Set.empty
    compileQueue.cancelAll()
  }

  def clean(recompile: Boolean): Future[Unit] = {
    cancel()

    def clean(
        connectionOpt: Option[BuildServerConnection],
        targetIds: Seq[BuildTargetIdentifier],
    ): Future[Unit] = {
      val cleaned = connectionOpt match {
        case None =>
          Future.failed(
            new Exception(
              s"No build server for target IDs ${targetIds.map(_.getUri).mkString(", ")}"
            )
          )
        case Some(connection) =>
          val params = new b.CleanCacheParams(targetIds.asJava)
          connection.clean(params).asScala
      }

      for {
        cleanResult <- cleaned
        if cleanResult.getCleaned() == true
        _ <-
          if (recompile)
            compileBatch(targetIds, Compilations.Clean).ignoreValue
          else Future.successful(())
      } yield ()
    }

    val groupedTargetIds = buildTargets.allBuildTargetIds
      .groupBy(buildTargets.buildServerOf(_))
      .toSeq
    Future
      .traverse(groupedTargetIds) { case (connectionOpt, targetIds) =>
        clean(connectionOpt, targetIds)
      }
      .ignoreValue
  }

  def expand(paths: Seq[AbsolutePath]): Future[Seq[b.BuildTargetIdentifier]] = {
    val expansions = paths.map(fileChanges.expand)
    Future.sequence(expansions).map(_.flatten)
  }

  private def compile(timeout: Option[Timeout])(
      targets: Seq[b.BuildTargetIdentifier]
  ): CancelableFuture[Map[BuildTargetIdentifier, b.CompileResult]] = {

    val targetsByBuildServer = targets
      .flatMap(target =>
        buildTargets.buildServerOf(target).map(_ -> target).toSeq
      )
      .groupBy { case (buildServer, _) =>
        buildServer
      }
      .map { case (buildServer, targets) =>
        val targets0 = targets.collect {
          case (_, target) if buildTargets.canCompile(target) =>
            target
        }
        (buildServer, targets0)
      }

    targetsByBuildServer.toList match {
      case Nil =>
        scribe.debug(
          s"No compilation targets found for ${targets.mkString(", ")}"
        )
        Future
          .successful(Map.empty[BuildTargetIdentifier, b.CompileResult])
          .asCancelable
      case (buildServer, targets) :: Nil =>
        compile(buildServer, targets, timeout)
          .map(res => targets.map(target => target -> res).toMap)
      case targetList =>
        val futures = targetList.map { case (buildServer, targets) =>
          compile(buildServer, targets, timeout).map(res =>
            targets.map(target => target -> res)
          )
        }
        CancelableFuture.sequence(futures).map(_.flatten.toMap)
    }
  }
  private def compile(
      connection: BuildServerConnection,
      targets: Seq[b.BuildTargetIdentifier],
      timeout: Option[Timeout],
  ): CancelableFuture[b.CompileResult] = {
    scribe.debug("Compiling " + targets.mkString(", "))
    val originId = "METALS-$" + UUID.randomUUID().toString
    val params = new b.CompileParams(targets.asJava)
    val addBestEffort =
      (connection.isBloop || connection.isScalaCLI) && bestEffortEnabled
    params.setOriginId(originId)
    if (userConfiguration().verboseCompilation && addBestEffort) {
      params.setArguments(List("--verbose", "--best-effort").asJava)
    } else if (userConfiguration().verboseCompilation) {
      params.setArguments(List("--verbose").asJava)
    } else if (addBestEffort) {
      params.setArguments(List("--best-effort").asJava)
    } else params.setArguments(Nil.asJava)
    targets.foreach { target =>
      isCompiling(target) = true
    }
    val compilation = connection.compile(params, timeout)

    onStartCompilation()

    val result = compilation.asScala
      .andThen { case result =>
        // any outcome, including failure and cancellation, ends this request's
        // "Compiling" progress (scalameta/metals#3464)
        buildClient().onCompileRequestFinished(originId, targets)
        updateCompiledTargetState(result)
        afterSuccessfulCompilation()

        // See https://github.com/scalacenter/bloop/issues/1067
        classes.rebuildIndex(
          targets,
          () => {
            refreshTestSuites()
            if (targets.exists(buildtargetInFocus().contains)) {
              languageClient.refreshModel()
            }
          },
        )
      }

    CancelableFuture(result, Cancelable(() => compilation.cancel(false)))
  }

  private def updateCompiledTargetState(result: Try[b.CompileResult]): Unit =
    result match {
      case Failure(_) =>
        isCompiling.clear()
      case Success(_) =>
        lastCompile = isCompiling.keySet
        isCompiling.clear()
    }
}

object Compilations {
  private sealed trait Kind
  // compiles the target together with previously compiled downstream targets
  private case object Regular extends Kind
  // target is already expanded to inverse dependency leaves
  private case object Cascade extends Kind
  // recompilation of all targets after clean, runs without timeout
  private case object Clean extends Kind

  private case class Request(
      target: b.BuildTargetIdentifier,
      kind: Kind,
  )
}
