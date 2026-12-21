package tests.mbt

import java.nio.file.Files

import scala.meta.internal.metals.MetalsEnrichments.*
import scala.meta.internal.metals.mbt.MbtTestClass
import scala.meta.internal.metals.mbt.MbtTestClassVerifier
import scala.meta.io.AbsolutePath

class MbtTestClassVerifierSuite extends munit.FunSuite {
  test("kotlin") {
    val workspace = AbsolutePath(Files.createTempDirectory("mbt-verifier"))
    workspace
      .resolve("a/CalcTest.kt")
      .writeText(
        """|package a
           |
           |class CalcTest {
           |  @Test fun adds() = check(1 + 1 == 2)
           |}
           |
           |abstract class BaseTest
           |
           |sealed class SealedTest
           |""".stripMargin
      )
    val candidates =
      List("a.CalcTest", "a.BaseTest", "a.SealedTest", "a.Missing")
        .map(name => MbtTestClass(name, "a/CalcTest.kt"))
    assertEquals(
      MbtTestClassVerifier.verify(candidates, workspace).map(_.className),
      List("a.CalcTest"),
    )
  }
}
