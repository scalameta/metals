package tests.codeactions

import scala.meta.internal.metals.codeactions.JavaReplaceTypeWithVar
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

  private val onlyReplaceTypeWithVar: CodeAction => Boolean =
    _.getTitle() == JavaReplaceTypeWithVar.title

  check(
    "type-to-var",
    """|package a;
       |
       |public class Example {
       |  public void run() {
       |    String na<<>>me = "hello";
       |  }
       |}
       |""".stripMargin,
    s"${JavaReplaceTypeWithVar.title}\n",
    """|package a;
       |
       |public class Example {
       |  public void run() {
       |    var name = "hello";
       |  }
       |}
       |""".stripMargin,
    fileName = "Example.java",
    filterAction = onlyReplaceTypeWithVar,
  )

  check(
    "type-to-var-multiline",
    """|package a;
       |
       |public class Example {
       |  public void run() {
       |    String
       |        na<<>>me =
       |            "hello";
       |  }
       |}
       |""".stripMargin,
    s"${JavaReplaceTypeWithVar.title}\n",
    """|package a;
       |
       |public class Example {
       |  public void run() {
       |    var
       |        name =
       |            "hello";
       |  }
       |}
       |""".stripMargin,
    fileName = "Example.java",
    filterAction = onlyReplaceTypeWithVar,
  )

  check(
    "not-offered-for-selection-in-initializer",
    """|package a;
       |
       |public class Example {
       |  int twice(int i) { return i * 2; }
       |  public void run() {
       |    int n = <<twice(1) + 2>>;
       |  }
       |}
       |""".stripMargin,
    "",
    """|package a;
       |
       |public class Example {
       |  int twice(int i) { return i * 2; }
       |  public void run() {
       |    int n = twice(1) + 2;
       |  }
       |}
       |""".stripMargin,
    fileName = "Example.java",
    filterAction = onlyReplaceTypeWithVar,
  )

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
