package pc

import tests.pc.BaseJavaCompletionSuite

/**
 * Bazel can pass flags meant for other compilers (here ECJ) in `javacopts`.
 * The presentation compiler should ignore them instead of failing with
 * `IllegalArgumentException: invalid flag`.
 */
class CompletionUnsupportedOptionsSuite extends BaseJavaCompletionSuite {

  override protected def javacOptions: List[String] =
    List("-g", "-err:all", "-warn:-unused", "-failOnWarning", "-Xlint:all")

  check(
    "ecj-flags",
    """package example;
      |
      |public class Example {
      |  public void test(String value) {
      |    value.isEm@@
      |  }
      |}
      |""".stripMargin,
    """|isEmpty()
       |""".stripMargin,
  )
}
