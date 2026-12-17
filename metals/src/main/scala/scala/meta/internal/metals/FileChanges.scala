package scala.meta.internal.metals

import scala.collection.concurrent.TrieMap
import scala.collection.mutable
import scala.concurrent.ExecutionContext
import scala.concurrent.Future

import scala.meta.internal.metals.MetalsEnrichments.*
import scala.meta.internal.metals.config.UserConfiguration
import scala.meta.io.AbsolutePath

import ch.epfl.scala.bsp4j.BuildTargetIdentifier

class FileChanges(
    buildTargets: BuildTargets,
    workspace: () => AbsolutePath,
    userConfig: () => UserConfiguration,
)(using
    ExecutionContext
) {
  private val previousSignatures = TrieMap[AbsolutePath, String]()
  private val dirtyBuildTargets = mutable.Set[BuildTargetIdentifier]()

  def addAllDirty(
      targets: IterableOnce[BuildTargetIdentifier]
  ): mutable.Set[BuildTargetIdentifier] =
    dirtyBuildTargets.addAll(targets)

  def buildTargetsToCompile(
      paths: Seq[(AbsolutePath, Fingerprint)],
      focusedDocumentBuildTarget: Option[BuildTargetIdentifier],
  ): Future[Seq[BuildTargetIdentifier]] =
    for {
      toCompile <- paths.foldLeft(
        Future.successful(Seq.empty[BuildTargetIdentifier])
      ) { case (toCompile, (path, fingerprint)) =>
        toCompile.flatMap { acc =>
          findBuildTargetIfShouldCompile(path, Some(fingerprint)).map(acc ++ _)
        }
      }
    } yield {
      val allToCompile =
        if (focusedDocumentBuildTarget.exists(dirtyBuildTargets(_)))
          toCompile ++ focusedDocumentBuildTarget
        else toCompile
      willCompile(allToCompile)
      allToCompile
    }

  /**
   * The `assumeDidNotChange` should be set when we want to assume that the file did not change
   * if it is not present in the `previousSignatures` (opened for the first time),
   * we set it to `true` for operations such as `didFocus` or `didOpen`.
   */
  def buildTargetToCompile(
      path: AbsolutePath,
      fingerprint: Option[Fingerprint],
      assumeDidNotChange: Boolean,
  ): Future[Option[BuildTargetIdentifier]] = {
    for {
      toCompile <- findBuildTargetIfShouldCompile(
        path,
        fingerprint,
        assumeDidNotChange,
      )
    } yield {
      willCompile(toCompile.toSeq)
      toCompile
    }
  }

  /**
   * Fingerprints are recorded before compilation finishes, so if it didn't
   * succeed we need to forget them and mark the targets as dirty again.
   * Otherwise saving the same content again would not retry the compilation.
   */
  def compilationCancelled(ids: Seq[BuildTargetIdentifier]): Unit = {
    val cancelled = ids.toSet
    for {
      path <- previousSignatures.keys
      if buildTargets.inverseSources(path).exists(cancelled)
    } previousSignatures.remove(path)
    dirtyBuildTargets.addAll(ids)
  }

  def willCompile(ids: Seq[BuildTargetIdentifier]): Unit =
    buildTargets
      .buildTargetTransitiveDependencies(ids.toList)
      .foreach(dirtyBuildTargets.remove)

  private def findBuildTargetIfShouldCompile(
      path: AbsolutePath,
      fingerprint: Option[Fingerprint],
      assumeDidNotChange: Boolean = false,
  ): Future[Option[BuildTargetIdentifier]] = {
    expand(path).map(
      _.filter { bt =>
        // Always check for changes first, since it also marks the inverse
        // dependencies as dirty, even if the target itself is already dirty
        val didChange =
          !assumeDidNotChange && didContentChange(path, fingerprint, bt)
        didChange || userConfig().buildOnFocus && dirtyBuildTargets.contains(bt)
      }
    )
  }

  def expand(
      path: AbsolutePath
  ): Future[Option[BuildTargetIdentifier]] = {
    val isCompilable =
      (path.isScalaOrJava || path.isKotlinFilename || path.isSbt) &&
        path.isWorkspaceSource(workspace()) &&
        !path.isDependencySource(workspace()) &&
        !buildTargets.isDependencySource(path) &&
        !buildTargets.checkIfGeneratedSource(path.toNIO) &&
        !path.isInTmpDirectory(workspace())

    if (isCompilable) {
      val targetOpt = buildTargets.inverseSourcesBsp(path)
      targetOpt.foreach {
        case tgts if tgts.isEmpty => scribe.warn(s"no build target for: $path")
        case _ =>
      }

      targetOpt
    } else
      Future.successful(None)
  }

  private def didContentChange(
      path: AbsolutePath,
      fingerprint: Option[Fingerprint],
      buildTarget: BuildTargetIdentifier,
  ): Boolean = {
    val didChange = didContentChange(path, fingerprint)
    if (didChange) {
      buildTargets
        .allInverseDependencies(buildTarget)
        .foreach { bt =>
          if (bt != buildTarget) dirtyBuildTargets.add(bt)
        }
    }
    didChange
  }

  private def didContentChange(
      path: AbsolutePath,
      fingerprint: Option[Fingerprint],
  ): Boolean = {
    fingerprint
      .map { fingerprint =>
        synchronized {
          if (previousSignatures.getOrElse(path, "") == fingerprint.md5)
            false
          else {
            previousSignatures.put(path, fingerprint.md5)
            true
          }
        }
      }
      .getOrElse(true)
  }

  def cancel(): Unit = previousSignatures.clear()
}
