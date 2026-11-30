package tests.codeactions

import scala.meta.internal.metals.codeactions.JavaExtractValueCodeAction

import org.eclipse.lsp4j as l

class JavaExtractValueLspSuite
    extends BaseCodeActionLspSuite("java-extract-value") {

  override protected def toPath(
      fileName: String,
      isSource: Boolean = true,
  ): String =
    if (isSource) s"a/src/main/java/a/$fileName"
    else s"a/$fileName"

  private def isExtractValue(action: l.CodeAction): Boolean =
    action.getTitle() == JavaExtractValueCodeAction.title

  check(
    "cursor",
    """|package a;
       |
       |import java.util.List;
       |
       |public class Example {
       |  void main(List<String> xs) {
       |    System.out.println(xs.st<<>>ream().count());
       |  }
       |}
       |""".stripMargin,
    s"""|${JavaExtractValueCodeAction.title}
        |""".stripMargin,
    """|package a;
       |
       |import java.util.List;
       |import java.util.stream.Stream;
       |
       |public class Example {
       |  void main(List<String> xs) {
       |    Stream<String> stream = xs.stream();
       |    System.out.println(stream.count());
       |  }
       |}
       |""".stripMargin,
    fileName = "Example.java",
    filterAction = isExtractValue,
  )

  check(
    "selection",
    """|package a;
       |
       |public class Example {
       |  int twice(int i) {
       |    return i * 2;
       |  }
       |
       |  void main() {
       |    System.out.println(<<twice(21) + 1>>);
       |  }
       |}
       |""".stripMargin,
    s"""|${JavaExtractValueCodeAction.title}
        |""".stripMargin,
    """|package a;
       |
       |public class Example {
       |  int twice(int i) {
       |    return i * 2;
       |  }
       |
       |  void main() {
       |    int value = twice(21) + 1;
       |    System.out.println(value);
       |  }
       |}
       |""".stripMargin,
    fileName = "Example.java",
    filterAction = isExtractValue,
  )

  check(
    "not-offered-in-branch",
    """|package a;
       |
       |public class Example {
       |  int f() {
       |    return 1;
       |  }
       |
       |  int main(boolean b) {
       |    return b ? <<f()>> : 0;
       |  }
       |}
       |""".stripMargin,
    "",
    """|package a;
       |
       |public class Example {
       |  int f() {
       |    return 1;
       |  }
       |
       |  int main(boolean b) {
       |    return b ? f() : 0;
       |  }
       |}
       |""".stripMargin,
    fileName = "Example.java",
    filterAction = isExtractValue,
  )
}
