package scala.meta.internal.metals

import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap

import scala.collection.immutable.VectorMap

import scala.meta.internal.io.FileIO
import scala.meta.internal.jdk.CollectionConverters.*
import scala.meta.internal.mtags.MD5
import scala.meta.internal.mtags.Md5Fingerprints
import scala.meta.io.AbsolutePath

final class MutableMd5Fingerprints extends Md5Fingerprints {
  private val fingerprints =
    new ConcurrentHashMap[AbsolutePath, VectorMap[String, Fingerprint]]()

  def getAllFingerprints(): Map[AbsolutePath, List[Fingerprint]] = {
    fingerprints.asScala.map { (path, snapshots) =>
      path -> snapshots.values.toList
    }.toMap
  }

  def addAll(fingerprints: Map[AbsolutePath, List[Fingerprint]]): Unit = {
    fingerprints.foreach { (path, fingerprints) =>
      fingerprints.foreach { fingerprint =>
        add(path, fingerprint)
      }
    }
  }

  def add(
      path: AbsolutePath,
      text: String,
      md5: Option[String] = None,
  ): Fingerprint = {
    val fingerprint = Fingerprint(text, md5.getOrElse(MD5.compute(text)))
    add(path, fingerprint)
    fingerprint
  }

  private def add(
      path: AbsolutePath,
      fingerprint: Fingerprint,
  ): Unit = {
    fingerprints.compute(
      path,
      { (_, previous) =>
        val snapshots =
          Option(previous).getOrElse(VectorMap.empty[String, Fingerprint])
        if (snapshots.contains(fingerprint.md5)) snapshots
        else snapshots.updated(fingerprint.md5, fingerprint)
      },
    )
    ()
  }

  override def lookupText(path: AbsolutePath, md5: String): Option[String] = {
    var matched = Option.empty[Fingerprint]
    fingerprints.computeIfPresent(
      path,
      { (_, snapshots) =>
        matched = snapshots.get(md5)
        matched.fold(snapshots)(fingerprint => VectorMap(md5 -> fingerprint))
      },
    )
    matched.map(_.text).orElse {
      val text = FileIO.slurp(path, StandardCharsets.UTF_8)
      val currentMD5 = MD5.compute(text)
      if (md5 == currentMD5) {
        val _ = add(path, text, Some(md5))
        Some(text)
      } else None
    }

  }

  override def loadLastValid(
      path: AbsolutePath,
      soughtMd5: String,
      charset: Charset,
  ): Option[String] = {
    val text = FileIO.slurp(path, charset)
    val md5 = MD5.compute(text)
    if (soughtMd5 != md5) {
      lookupText(path, soughtMd5)
    } else {
      Some(text)
    }
  }

  override def toString: String = s"Md5FingerprintProvider($fingerprints)"
}

case class Fingerprint(text: String, md5: String) {
  def isEmpty: Boolean = md5.isEmpty()
}
object Fingerprint {
  def empty: Fingerprint = Fingerprint("", "")
}
