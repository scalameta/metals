package tests.codeactions

import scala.meta.internal.metals.codeactions.JavaExtractTypeToFile

import org.eclipse.lsp4j as l

class JavaExtractTypeToFileLspSuite
    extends BaseCodeActionLspSuite("java-extract-type") {

  override protected def toPath(
      fileName: String,
      isSource: Boolean = true,
  ): String =
    if (isSource) s"a/src/main/java/a/$fileName"
    else s"a/$fileName"

  private def isExtract(action: l.CodeAction): Boolean =
    action.getTitle().startsWith("Extract `")

  private def assertFile(name: String, expected: String): Unit =
    assertNoDiff(
      server.bufferContents(s"a/src/main/java/a/$name"),
      expected,
    )

  check(
    "second-class",
    """|package a;
       |
       |import java.util.List;
       |import java.util.Map;
       |
       |public class Example {
       |  List<String> xs;
       |}
       |
       |/** Helper docs. */
       |class <<Helper>> {
       |  Map<String, String> m;
       |}
       |""".stripMargin,
    s"""|${JavaExtractTypeToFile.title("Helper")}
        |""".stripMargin,
    """|package a;
       |
       |import java.util.List;
       |import java.util.Map;
       |
       |public class Example {
       |  List<String> xs;
       |}
       |""".stripMargin,
    fileName = "Example.java",
    filterAction = isExtract,
    extraOperations = assertFile(
      "Helper.java",
      """|package a;
         |
         |import java.util.Map;
         |
         |/** Helper docs. */
         |class Helper {
         |  Map<String, String> m;
         |}
         |""".stripMargin,
    ),
  )

  check(
    "not-offered-for-single-type",
    """|package a;
       |
       |class <<Other>> {}
       |""".stripMargin,
    "",
    """|package a;
       |
       |class Other {}
       |""".stripMargin,
    fileName = "Example.java",
    filterAction = isExtract,
  )

  check(
    "not-offered-for-sealed",
    """|package a;
       |
       |sealed interface Shape {}
       |final class <<Circle>> implements Shape {}
       |""".stripMargin,
    "",
    """|package a;
       |
       |sealed interface Shape {}
       |final class Circle implements Shape {}
       |""".stripMargin,
    fileName = "Example.java",
    filterAction = isExtract,
  )

  check(
    "middle-type-keeps-spacing",
    """|package a;
       |
       |public class Example {}
       |
       |interface <<Middle>> {
       |  void run();
       |}
       |
       |enum Last { A }
       |""".stripMargin,
    s"""|${JavaExtractTypeToFile.title("Middle")}
        |""".stripMargin,
    """|package a;
       |
       |public class Example {}
       |
       |enum Last { A }
       |""".stripMargin,
    fileName = "Example.java",
    filterAction = isExtract,
    extraOperations = assertFile(
      "Middle.java",
      """|package a;
         |
         |interface Middle {
         |  void run();
         |}
         |""".stripMargin,
    ),
  )

  check(
    "not-offered-in-body",
    """|package a;
       |
       |public class Example {}
       |
       |class Helper {
       |  int <<x>>;
       |}
       |""".stripMargin,
    "",
    """|package a;
       |
       |public class Example {}
       |
       |class Helper {
       |  int x;
       |}
       |""".stripMargin,
    fileName = "Example.java",
    filterAction = isExtract,
  )
}
