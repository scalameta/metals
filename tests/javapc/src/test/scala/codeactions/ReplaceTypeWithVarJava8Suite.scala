package codeactions

import java.nio.file.Paths

import scala.meta.internal.metals.CompilerOffsetParams
import scala.meta.internal.metals.EmptyCancelToken
import scala.meta.pc.CodeActionId

import tests.pc.BaseJavaPCSuite

class ReplaceTypeWithVarJava8Suite extends BaseJavaPCSuite {

  override protected def javacOptions: List[String] = List("--release", "8")

  test("not-offered-before-java-10") {
    val (code, offset) = params(
      """|class A {
         |    void run() {
         |        String na@@me = "a";
         |    }
         |}
         |""".stripMargin
    )
    val edits = presentationCompiler
      .codeAction(
        CompilerOffsetParams(
          Paths.get("A.java").toUri,
          code,
          offset,
          EmptyCancelToken,
        ),
        CodeActionId.ReplaceTypeWithVar,
        java.util.Optional.empty[Object](),
      )
      .get()
    assert(edits.isEmpty(), edits.toString())
  }
}
