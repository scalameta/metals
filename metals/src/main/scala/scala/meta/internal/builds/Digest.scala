package scala.meta.internal.builds

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.security.MessageDigest
import javax.xml.parsers.SAXParserFactory

import scala.util.Success
import scala.util.Try
import scala.util.control.NonFatal
import scala.xml.Comment
import scala.xml.Node

import scala.meta.internal.builds.Digest.Status
import scala.meta.internal.io.PathIO
import scala.meta.internal.metals.MetalsEnrichments.*
import scala.meta.internal.mtags.MD5
import scala.meta.internal.parsing.Trees
import scala.meta.io.AbsolutePath

import ujson.BytesRenderer

case class Digest(
    md5: String,
    status: Status,
    millis: Long,
)

object Digest {

  /**
   * Bump up this version if parameters outside of the sbt sources themselves require
   * re-running `bloopInstall`. For example a SemanticDB or Bloop version upgrade.
   */
  val version: String = "v5"
  sealed abstract class Status(val value: Int)
      extends Product
      with Serializable {
    import Status.*
    def isRequested: Boolean = this == Requested
    def isStarted: Boolean = this == Started
    def isRejected: Boolean = this == Rejected
    def isFailed: Boolean = this == Failed
    def isInstalled: Boolean = this == Installed
    def isCancelled: Boolean = this == Cancelled
  }
  object Status {
    case object Requested extends Status(0)
    case object Started extends Status(1)
    case object Rejected extends Status(2)
    case object Failed extends Status(3)
    case object Installed extends Status(4)
    case object Cancelled extends Status(5)
    case class Unknown(n: Int) extends Status(n)
    def all: List[Status] =
      List(
        Requested,
        Started,
        Rejected,
        Failed,
        Installed,
        Cancelled,
      )
  }

  def digestDirectory(
      path: AbsolutePath,
      digest: MessageDigest,
  ): Boolean = {
    if (!path.isDirectory) true
    else {
      path.list.forall { file => digestFile(file, digest) }
    }
  }

  def digestFileBytes(
      path: AbsolutePath,
      digest: MessageDigest,
  ): Boolean = {
    if (path.isFile) {
      digest.update(path.readAllBytes)
    }
    true
  }

  def digestFile(
      path: AbsolutePath,
      digest: MessageDigest,
  ): Boolean = {
    val ext = PathIO.extension(path.toNIO)
    val isScala = Set("sbt", "scala", "sc", "mill")(ext)
    // we can have both gradle and gradle.kts and build plugins can be written in any of three languages
    val isGeneralJVM =
      Set("gradle", "groovy", "gradle.kts", "java", "kts").exists(
        path.toString().endsWith(_)
      )
    val isXml = ext == "xml"

    if (!path.isFile) {
      true
    } else if (isScala) {
      digestScala(path, digest)
    } else if (isGeneralJVM) {
      digestGeneralJvm(path, digest)
    } else if (isXml) {
      digestXml(path, digest)
    } else if (path.isBazelRelatedPath) {
      digestBazel(path, digest)
    } else {
      true
    }
  }

  def digestBazel(
      file: AbsolutePath,
      digest: MessageDigest,
  ): Boolean = {
    try {
      Files
        .readAllLines(file.toNIO)
        .asScala
        .filterNot(_.trim().startsWith("#"))
        .mkString("\n")
        .split("\\s+")
        .foreach { word => digest.update(word.getBytes()) }
      true
    } catch {
      case NonFatal(_) =>
        false
    }
  }

  def digestXml(
      file: AbsolutePath,
      digest: MessageDigest,
  ): Boolean = {

    import scala.xml.XML
    def digestElement(node: Node): Boolean = {
      node match {
        // ignore comments, see MavenDigestSuite for example
        case _: Comment => true
        case _ =>
          for {
            attr <- node.attributes
            _ = digest.update(attr.key.getBytes())
            value <- attr.value
          } digest.update(value.toString().getBytes())

          node.child.forall(digestElement)
      }
    }
    try {
      val factory = SAXParserFactory.newInstance()
      factory.setFeature(
        "http://apache.org/xml/features/disallow-doctype-decl",
        false,
      )
      factory.setFeature(
        "http://xml.org/sax/features/external-general-entities",
        false,
      )
      factory.setFeature(
        "http://xml.org/sax/features/external-parameter-entities",
        false,
      )
      factory.setFeature(
        "http://apache.org/xml/features/nonvalidating/load-external-dtd",
        false,
      )
      factory.setXIncludeAware(false)
      val saxParser = factory.newSAXParser()
      val xml = XML.withSAXParser(saxParser).loadFile(file.toNIO.toFile)
      val elementsDigested = digestElement(xml)
      xml.text.split("\\s+").foreach(word => digest.update(word.getBytes))
      elementsDigested
    } catch {
      case NonFatal(ex) =>
        scribe.error("XML error:", ex)
        false
    }
  }

  def digestGeneralJvm(
      file: AbsolutePath,
      digest: MessageDigest,
  ): Boolean = {
    try {
      Files
        .readAllLines(file.toNIO)
        .asScala
        .mkString("\n")
        .replaceAll("""//.*""", "") // replace any inline comment
        .split("\\s+")
        .foreach { word => digest.update(word.getBytes()) }
      true
    } catch {
      case NonFatal(_) =>
        false
    }
  }

  def digestScala(
      file: AbsolutePath,
      digest: MessageDigest,
  ): Boolean = {
    try {
      val input = file.toInput
      val tokens = Trees.defaultTokenized(input).get
      tokens.foreach {
        case token if token.isWhiteSpaceOrComment => // Do nothing
        case token =>
          val bytes = StandardCharsets.UTF_8.encode(token.pos.text)
          digest.update(token.productPrefix.getBytes())
          digest.update(bytes)
      }
      true
    } catch {
      case NonFatal(_) =>
        false
    }
  }

  def digestJson(
      file: AbsolutePath,
      digest: MessageDigest,
  ): Boolean = {
    Try(ujson.read(file.readText)) match {
      case Success(json) =>
        val bytes = json.transform(BytesRenderer()).toByteArray()
        digest.update(bytes)
        true
      case _ => false
    }
  }
}

trait Digestable {
  def current(workspace: AbsolutePath): Option[String] = {
    if (!workspace.isDirectory) None
    else {
      val digest = MessageDigest.getInstance("MD5")
      // we skip the version in tests, so that we don't have to manually update the digests in tests
      // when changing the version
      if (System.getProperty("metals.testing") == null) {
        digest.update(Digest.version.getBytes(StandardCharsets.UTF_8))
      }

      digest.update(workspace.toString.getBytes(StandardCharsets.UTF_8))
      val isSuccess = digestWorkspace(workspace, digest)
      if (isSuccess) Some(MD5.bytesToHex(digest.digest()))
      else None
    }
  }

  protected def digestWorkspace(
      absolutePath: AbsolutePath,
      digest: MessageDigest,
  ): Boolean
}
