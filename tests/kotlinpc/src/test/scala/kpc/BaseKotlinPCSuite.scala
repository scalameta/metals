package kpc

import java.lang.reflect.Proxy
import java.net.URI
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentLinkedQueue

import scala.jdk.CollectionConverters._

import scala.meta.internal.kpc.KotlinPresentationCompiler
import scala.meta.internal.metals.CompilerOffsetParams
import scala.meta.internal.metals.CompilerVirtualFileParams
import scala.meta.pc.PresentationCompiler

import org.slf4j.Logger

/** Two source files and a compiler on them, with stdlib only. */
abstract class BaseKotlinPCSuite extends munit.FunSuite {

  protected val model: String =
    """|package demo
       |
       |/** A user. */
       |data class User(val name: String, val age: Int) {
       |  fun isAdult(): Boolean = age >= 18
       |}
       |
       |fun greet(u: User): String = "Hi ${u.name}"
       |""".stripMargin

  protected val main: String =
    """|package demo
       |
       |fun main() {
       |  val u = User("Ann", 3)
       |  val msg = greet(u)
       |  println(msg.uppercase())
       |  val xs = listOf(1, 2, 3).map { it * 2 }
       |  val sb = java.lang.StringBuilder()
       |}
       |""".stripMargin

  protected val stdlib: Path = KotlinPresentationCompiler.stdlibJar.get

  private val dir: Path = Files.createTempDirectory("kotlinpc")
  protected val modelPath: Path = write("demo/Model.kt", model)
  protected val mainPath: Path = write("demo/Main.kt", main)

  protected def write(rel: String, text: String): Path = {
    val p = dir.resolve(rel)
    Files.createDirectories(p.getParent)
    Files.write(p, text.getBytes(StandardCharsets.UTF_8))
  }

  // Errors that the compiler logs in place of a failed result.
  private val failures = new ConcurrentLinkedQueue[String]()
  protected val logger: Logger = Proxy
    .newProxyInstance(
      getClass.getClassLoader,
      Array(classOf[Logger]),
      (_, method, args) => {
        if (method.getName == "error")
          failures.add(Option(args).toList.flatten.mkString(" "))
        if (method.getReturnType == classOf[Boolean]) java.lang.Boolean.FALSE
        else null
      },
    )
    .asInstanceOf[Logger]

  protected lazy val pc: PresentationCompiler =
    KotlinPresentationCompiler()
      .withLogger(logger)
      .newInstance(
        "demo",
        List(stdlib).asJava,
        Nil.asJava,
        () => List(modelPath, mainPath).asJava,
      )

  override def afterEach(context: AfterEach): Unit = {
    val logged = failures.asScala.toList
    failures.clear()
    assertEquals(logged, Nil, "the compiler logged a failure")
  }

  override def afterAll(): Unit = pc.shutdown()

  /** Params of an edit, with diagnostics. */
  protected def changed(uri: URI, text: String): CompilerVirtualFileParams =
    CompilerVirtualFileParams(uri, text, shouldReturnDiagnostics = true)

  /** Params for `text` with the caret at `@@`, which is removed. */
  protected def at(path: Path, text: String): CompilerOffsetParams = {
    val offset = text.indexOf("@@")
    assert(offset >= 0, "missing @@")
    CompilerOffsetParams(path.toUri, text.replace("@@", ""), offset)
  }

  protected def caret(
      text: String,
      before: String,
      inserted: String = "@@",
  ): String =
    text.replace(before, inserted + before)

  protected def completions(
      text: String,
      compiler: PresentationCompiler = pc,
  ): List[String] =
    compiler
      .complete(at(mainPath, text))
      .get()
      .getItems
      .asScala
      .map(_.getLabel)
      .toList

  protected def importing(name: String): String =
    main.replace("package demo\n", s"package demo\nimport $name\n")

  protected def errors(
      path: Path,
      text: String,
      compiler: PresentationCompiler = pc,
  ): List[String] =
    compiler
      .didChange(changed(path.toUri, text))
      .get()
      .asScala
      .map(d => s"${d.getCode.getLeft}: ${d.getMessage.getLeft}")
      .toList

  // A session that matches every buffer, so that the next edit of Model.kt
  // is analysed in a copy of the file.
  protected def syncSession(): Unit = syncWith(main, model)

  /** Sets Main.kt to `mainText` and Model.kt to `modelText` in one session. */
  protected def syncWith(mainText: String, modelText: String): Unit = {
    pc.didChange(changed(mainPath.toUri, mainText)).get()
    pc.didChange(changed(modelPath.toUri, modelText)).get()
  }
}
