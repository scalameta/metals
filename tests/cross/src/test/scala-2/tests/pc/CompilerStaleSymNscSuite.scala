package tests.pc

import scala.meta.internal.pc.ScalaPresentationCompiler

import tests.BaseCompletionSuite

/**
 * Uses the internals of the Scala 2 compiler, so it is compiled only with
 * Scala 2.
 */
class CompilerStaleSymNscSuite extends BaseCompletionSuite {

  test("new-source-retains-incomplete-companion-owner") {
    val compiler =
      presentationCompiler.asInstanceOf[ScalaPresentationCompiler].newCompiler()
    try {
      val text =
        "package sample; object Model { final case class Nested(value: Int) }"
      val modelUnit = compiler.addCompilationUnit(
        text,
        tmp.resolve("Model.scala").toNIO.toUri.toString,
        None
      )
      // Source loading enters declarations before completing lazy members.
      compiler.currentRun.compileLate(modelUnit)
      val model = compiler.rootMirror.staticModule("sample.Model")
      val before = compiler.currentRunId
      compiler.addCompilationUnit(
        "object Next { val value = 1 }",
        tmp.resolve("Next.scala").toNIO.toUri.toString,
        None
      )
      assert(compiler.currentRunId > before)
      val nested = model.moduleClass.info.member(compiler.TypeName("Nested"))
      assert(nested != compiler.NoSymbol)
      assert(nested.companionModule != compiler.NoSymbol)
    } finally compiler.askShutdown()
  }

  test("unchanged-evicted-source-retains-typer-run") {
    val compiler =
      presentationCompiler.asInstanceOf[ScalaPresentationCompiler].newCompiler()
    try {
      val uri = tmp.resolve("Cached.scala").toURI.toString
      val text = "class Cached"
      val cached = compiler.addCompilationUnit(text, uri, None)
      compiler.currentRun.compileLate(cached)
      compiler.unitOfFile.remove(cached.source.file)
      val before = compiler.currentRunId
      compiler.addCompilationUnit(text, uri, None)
      assertEquals(compiler.currentRunId, before)
    } finally compiler.askShutdown()
  }
}
