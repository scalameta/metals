package tests.codeactions

import scala.meta.internal.metals.codeactions.JavaReplaceVarWithType

import org.eclipse.lsp4j.CodeAction
import tests.MbtTestInitializer

class JavaReplaceVarWithTypeLspSuite
    extends BaseCodeActionLspSuite(
      "java-replace-var",
      MbtTestInitializer,
      useMbtLayout = true,
    ) {

  override protected def toPath(
      fileName: String,
      isSource: Boolean = true,
  ): String =
    if (isSource) s"a/src/main/java/a/$fileName"
    else s"a/$fileName"

  private val onlyReplaceVar: CodeAction => Boolean =
    _.getTitle() == JavaReplaceVarWithType.title

  check(
    "string",
    """|package a;
       |
       |public class Example {
       |  public void run() {
       |    var na<<>>me = "hello";
       |  }
       |}
       |""".stripMargin,
    s"${JavaReplaceVarWithType.title}\n",
    """|package a;
       |
       |public class Example {
       |  public void run() {
       |    String name = "hello";
       |  }
       |}
       |""".stripMargin,
    fileName = "Example.java",
    filterAction = onlyReplaceVar,
  )
}
