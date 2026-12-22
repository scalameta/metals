package tests

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

import scala.util.control.NonFatal

import scala.meta.Dialect
import scala.meta.internal.jdk.CollectionConverters._
import scala.meta.internal.metals.ClasspathSearch
import scala.meta.internal.metals.Docstrings
import scala.meta.internal.metals.ExcludedPackagesHandler
import scala.meta.internal.metals.JdkSources
import scala.meta.internal.mtags.Mtags
import scala.meta.io.AbsolutePath

import coursierapi.Fetch
import coursierapi.MavenRepository
import coursierapi.Repository
import munit.Assertions.fail
import org.eclipse.lsp4j.MarkupContent
import org.eclipse.lsp4j.jsonrpc.messages.{Either => JEither}

trait PCSuite {

  def dialect: Dialect

  def tmp: AbsolutePath

  protected val index = new DelegatingGlobalSymbolIndex()
  protected val workspace = new TestingWorkspaceSearch

  protected val allRepos: Seq[Repository] =
    List(
      MavenRepository.of(
        "https://maven-central.storage-download.googleapis.com/maven2/"
      )
    ) ++ Repository.defaults().asScala.toSeq

  protected def createFetch(): Fetch =
    Fetch.create().withRepositories(allRepos: _*)

  protected def indexJdkSources(): Unit = JdkSources() match {
    case Right(jdk) =>
      // We don't actually need to index, since java toplevels are trivial.
      index.underlying.addIndexedSourceJar(jdk, Nil, dialect)
    case _ =>
  }

  protected def extraLibraries(f: Fetch): Seq[Path] =
    f.fetch().asScala.map(_.toPath()).toSeq

  protected def search(
      myclasspath: Seq[Path]
  ): TestingSymbolSearch = {
    new TestingSymbolSearch(
      ClasspathSearch
        .fromClasspath(myclasspath, ExcludedPackagesHandler.default),
      new Docstrings(index, () => Mtags.testingSingleton),
      workspace,
      index
    )
  }

  def params(code: String, filename: String): (String, Int) = {
    val code2 = code.replace("@@", "")
    val offset = code.indexOf("@@")
    if (offset < 0) {
      fail("missing @@")
    }

    addSourceToIndex(filename, code2)
    (code2, offset)
  }

  def hoverParams(
      code: String,
      filename: String = "test.java"
  ): (String, Int, Int) = {
    val code2 = code.replace("@@", "").replace("%<%", "").replace("%>%", "")
    val positionOffset =
      code.replace("%<%", "").replace("%>%", "").indexOf("@@")
    val startOffset = code.replace("@@", "").indexOf("%<%")
    val endOffset = code.replace("@@", "").replace("%<%", "").indexOf("%>%")
    (positionOffset, startOffset, endOffset) match {
      case (po, so, eo) if po < 0 && so < 0 && eo < 0 =>
        fail("missing @@ and (%<% and %>%)")
      case (_, so, eo) if so >= 0 && eo >= 0 =>
        (code2, so, eo)
      case (po, _, _) =>
        addSourceToIndex(filename, code2)
        (code2, po, po)
    }
  }

  def autoImportsParams(
      code: String,
      filename: String = "test.scala"
  ): (String, String, Int) = {
    val targetRegex = "<<(.+)>>".r
    val targetMatch = targetRegex.findAllMatchIn(code).toList match {
      case Nil => fail("Missing <<target>>")
      case t :: Nil => t
      case _ => fail("Multiple <<targets>> found")
    }
    val target = targetMatch.group(1)
    val code2 = code.replace("<<", "").replace(">>", "")
    val offset = targetMatch.start

    addSourceToIndex(filename, code2)

    (code2, target, offset)
  }

  private def addSourceToIndex(filename: String, code2: String): Unit = {
    val file = tmp.resolve(filename)
    Files.createDirectories(file.toNIO.getParent)
    Files.write(file.toNIO, code2.getBytes(StandardCharsets.UTF_8))
    try index.addSourceFile(file, Some(tmp), dialect)
    catch {
      case NonFatal(e) =>
        println(s"warn: ${e.getMessage}")
    }
    workspace.inputs(file.toURI.toString()) = (code2, dialect)
  }

  protected def packageName(name: String): String = {
    if (name.isEmpty()) {
      throw new IllegalArgumentException("package name cannot be empty")
    }
    name.toLowerCase.split(" ").mkString("_").replaceAll("[^a-z0-9_]", "")
  }

  def doc(e: JEither[String, MarkupContent]): String = {
    if (e == null) ""
    else if (e.isLeft) {
      " " + e.getLeft
    } else {
      " " + e.getRight.getValue
    }
  }.trim
}
