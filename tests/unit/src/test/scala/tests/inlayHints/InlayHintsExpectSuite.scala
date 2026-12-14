package tests.inlayHints

import scala.meta.internal.metals.BuildInfo as V
import scala.meta.pc.PresentationCompiler

import tests.BaseInlayHintsExpectSuite
import tests.InputProperties
import tests.TestScala3Compiler

class InlayHintsExpectSuite
    extends BaseInlayHintsExpectSuite(
      "inlayHints",
      InputProperties.scala2(),
    ) {
  override lazy val compiler: PresentationCompiler =
    TestScala3Compiler
      .compiler(V.scala213, "", InputProperties.scala2())(using
        munitExecutionContext
      )
      .get
}
