package tests.pc

import java.nio.file.Path
import java.nio.file.Paths

import scala.meta.internal.metals.CompilerOffsetParams
import scala.meta.internal.metals.EmptyCancelToken
import scala.meta.internal.pc.PresentationCompilerConfigImpl
import scala.meta.internal.semanticdb.TextDocument

import coursierapi.Fetch
import tests.BasePCSuite

class BinarySourcePromotionSuite extends BasePCSuite {

  override protected def config: PresentationCompilerConfigImpl =
    PresentationCompilerConfigImpl(emitDiagnostics = true)

  override protected def extraLibraries(fetch: Fetch): Seq[Path] = {
    val classes = classOf[promotion.Envelope].getProtectionDomain.getCodeSource
    Seq(Paths.get(classes.getLocation.toURI))
  }

  def check(filename: String, code: String): TextDocument = {
    val uri = tmp.resolve(filename).toURI
    val bytes = presentationCompiler.semanticdbTextDocument(uri, code).get()
    val doc = TextDocument.parseFrom(bytes)
    assert(doc.occurrences.nonEmpty)
    assertEquals(doc.diagnostics.map(_.message), Nil)
    doc
  }

  test("nested-result-from-classfile-then-source") {
    assume(
      classOf[promotion.Envelope].getResource("Envelope.tasty") == null,
      "test classes were compiled by Scala 3"
    )

    // Typing Payload first loads Envelope.Result from the test classpath.
    val payload = check(
      "Payload.scala",
      """|package tests.pc.promotion
         |class Payload { def discard(): Envelope.Result = new Envelope.Result }
         |""".stripMargin
    )
    assert(
      payload.occurrences.exists(
        _.symbol == "tests/pc/promotion/Envelope.Result#"
      ),
      "Envelope.Result was not loaded from the classfile"
    )
    val envelope =
      """|package tests.pc.promotion
         |trait Envelope {
         |  def payload: Payload
         |  def discard(): Envelope.Base = payload.discard()
         |}
         |object Envelope { class Base; final class Result extends Base }
         |""".stripMargin
    check("Envelope.scala", envelope)
    check("Envelope.scala", envelope + "// edited\n")
  }

  val sourceEnvelope: String =
    """|package tests.pc.srcsrc
       |trait Envelope {
       |  def payload: Payload
       |  def discard(): Envelope.Base = payload.discard()
       |}
       |object Envelope { class Base; final class Result extends Base }
       |""".stripMargin
  val sourcePayload: String =
    """|package tests.pc.srcsrc
       |class Payload { def discard(): Envelope.Result = new Envelope.Result }
       |""".stripMargin

  def register(filename: String, code: String): Unit = {
    val uri = tmp.resolve(filename).toURI
    presentationCompiler.semanticdbTextDocument(uri, code).get()
  }

  def hover(filename: String, code: String): Unit = {
    val uri = tmp.resolve(filename).toURI
    val params =
      CompilerOffsetParams(uri, code, code.indexOf("discard"), EmptyCancelToken)
    presentationCompiler.hover(params).get()
  }

  test("nested-result-from-source-then-closed-and-reopened") {
    register("Envelope.scala", sourceEnvelope)
    check("Payload.scala", sourcePayload)
    presentationCompiler.didClose(tmp.resolve("Envelope.scala").toURI)
    hover("Payload.scala", sourcePayload)
    check("Envelope.scala", sourceEnvelope)
  }

  test("nested-result-from-source-then-edited") {
    register("Envelope.scala", sourceEnvelope)
    check("Payload.scala", sourcePayload)
    check("Envelope.scala", sourceEnvelope + "// edited\n")
    check("Payload.scala", sourcePayload + "// edited\n")
    check("Envelope.scala", sourceEnvelope + "// edited twice\n")
  }
}

package promotion {
  trait Envelope
  object Envelope {
    class Base
    final class Result extends Base
  }
}
