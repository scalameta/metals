package tests

import scala.meta.internal.metals.BuildInfo as V
import scala.meta.internal.metals.CompilerVirtualFileParams
import scala.meta.internal.metals.EmptyCancelToken
import scala.meta.internal.metals.EmptyReportContext
import scala.meta.internal.metals.MetalsEnrichments.*
import scala.meta.internal.metals.SemanticTokensProvider

class SemanticTokensExpectSuite extends DirectoryExpectSuite("semanticTokens") {

  override lazy val input: InputProperties = InputProperties.scala2()
  private lazy val compiler = TestScala3Compiler
    .compiler(V.scala213, "", input)(using munitExecutionContext)
    .get
  override def testCases(): List[ExpectTestCase] = {
    input.scalaFiles.map { file =>
      ExpectTestCase(
        file,
        () => {
          val params = CompilerVirtualFileParams(
            file.file.toURI,
            file.code,
            EmptyCancelToken,
          )
          val nodes = compiler.semanticTokens(params).get().asScala.toList

          val tokens = SemanticTokensProvider.provide(
            nodes,
            params,
            file.file,
            isScala3 = false,
            MetalsTestEnrichments.emptyTrees,
          )(using EmptyReportContext)

          TestSemanticTokens.semanticString(
            file.code,
            tokens.toList.map(_.toInt),
          )
        },
      )
    }
  }

  override def afterAll(): Unit = {
    compiler.shutdown()
  }
}
