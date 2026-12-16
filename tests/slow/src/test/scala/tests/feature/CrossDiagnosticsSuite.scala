package tests.feature

import scala.meta.internal.metals.{BuildInfo => V}

import tests.BaseLspSuite

abstract class BaseCrossDiagnosticsSuite(scala3Version: String)
    extends BaseLspSuite(s"slow-diagnostics-$scala3Version") {

  test("kind-projector") {
    cleanWorkspace()
    for {
      _ <- initialize(
        s"""
           |/metals.json
           |{
           |  "a": { "scalaVersion": "${scala3Version}" }
           |}
           |/a/src/main/scala/a/A.scala
           |
           |object *
           |
           |given Conversion[*.type, List[*.type]] with
           |  def apply(ast: *.type) = ast :: Nil
           |
        """.stripMargin
      )
      _ <- server.didOpen("a/src/main/scala/a/A.scala")
      _ <- server.didChange("a/src/main/scala/a/A.scala")(txt => txt + "\n")
      _ = assertNoDiagnostics()
    } yield ()
  }
}

class CrossDiagnosticsSuite extends BaseCrossDiagnosticsSuite(V.scala3)

class CrossDiagnostics39Suite extends BaseCrossDiagnosticsSuite(V.scalaLTS39)
