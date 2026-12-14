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
  check(
    "nested-sealed-without-permits-blocks",
    """|package a;
       |
       |public class Example {
       |  static sealed class Base {}
       |}
       |
       |final class <<Helper>> extends Example.Base {}
       |""".stripMargin,
    "",
    """|package a;
       |
       |public class Example {
       |  static sealed class Base {}
       |}
       |
       |final class Helper extends Example.Base {}
       |""".stripMargin,
    fileName = "Example.java",
    filterAction = isExtract,
  )

  check(
    "sealed-with-permits-is-allowed",
    """|package a;
       |
       |public class Example {}
       |
       |sealed interface Shape permits Circle {}
       |
       |final class <<Circle>> implements Shape {}
       |""".stripMargin,
    s"""|${JavaExtractTypeToFile.title("Circle")}
        |""".stripMargin,
    """|package a;
       |
       |public class Example {}
       |
       |sealed interface Shape permits Circle {}
       |""".stripMargin,
    fileName = "Example.java",
    expectNoDiagnostics = false, // the new file is only in the editor buffer
    filterAction = isExtract,
    extraOperations = assertFile(
      "Circle.java",
      """|package a;
         |
         |final class Circle implements Shape {}
         |""".stripMargin,
    ),
  )

  check(
    "dollar-in-name",
    """|package a;
       |
       |public class Example {}
       |
       |class <<Helper$Impl>> {}
       |""".stripMargin,
    s"""|${JavaExtractTypeToFile.title("Helper$Impl")}
        |""".stripMargin,
    """|package a;
       |
       |public class Example {}
       |""".stripMargin,
    fileName = "Example.java",
    filterAction = isExtract,
  )

  check(
    "annotation-string-mentions-name",
    """|package a;
       |
       |public class Example {}
       |
       |@SuppressWarnings("class Helper")
       |class <<Helper>> {}
       |""".stripMargin,
    s"""|${JavaExtractTypeToFile.title("Helper")}
        |""".stripMargin,
    """|package a;
       |
       |public class Example {}
       |""".stripMargin,
    fileName = "Example.java",
    filterAction = isExtract,
    extraOperations = assertFile(
      "Helper.java",
      """|package a;
         |
         |@SuppressWarnings("class Helper")
         |class Helper {}
         |""".stripMargin,
    ),
  )

  check(
    "javadoc-containing-comment-opener",
    """|package a;
       |
       |public class Example {}
       |
       |/** The token /* starts a comment. */
       |class <<Helper>> {}
       |""".stripMargin,
    s"""|${JavaExtractTypeToFile.title("Helper")}
        |""".stripMargin,
    """|package a;
       |
       |public class Example {}
       |""".stripMargin,
    fileName = "Example.java",
    filterAction = isExtract,
    extraOperations = assertFile(
      "Helper.java",
      """|package a;
         |
         |/** The token /* starts a comment. */
         |class Helper {}
         |""".stripMargin,
    ),
  )

  check(
    "keeps-declaration-on-the-same-line",
    """|package a;
       |
       |class Example {} class <<Helper>> {}
       |""".stripMargin,
    s"""|${JavaExtractTypeToFile.title("Helper")}
        |""".stripMargin,
    """|package a;
       |
       |class Example {}
       |""".stripMargin,
    fileName = "Example.java",
    filterAction = isExtract,
  )

  check(
    "comment-opener-in-string-before-javadoc",
    """|package a;
       |
       |public class Example { String marker = "/**"; }
       |
       |/** Helper docs. */
       |class <<Helper>> {}
       |""".stripMargin,
    s"""|${JavaExtractTypeToFile.title("Helper")}
        |""".stripMargin,
    """|package a;
       |
       |public class Example { String marker = "/**"; }
       |""".stripMargin,
    fileName = "Example.java",
    filterAction = isExtract,
    extraOperations = assertFile(
      "Helper.java",
      """|package a;
         |
         |/** Helper docs. */
         |class Helper {}
         |""".stripMargin,
    ),
  )

  check(
    "javadoc-at-file-start",
    """|/** Helper docs. */
       |class <<Helper>> {}
       |
       |public class Example {}
       |""".stripMargin,
    s"""|${JavaExtractTypeToFile.title("Helper")}
        |""".stripMargin,
    """|public class Example {}
       |""".stripMargin,
    fileName = "Example.java",
    filterAction = isExtract,
    extraOperations = assertFile(
      "Helper.java",
      """|/** Helper docs. */
         |class Helper {}
         |""".stripMargin,
    ),
  )
}
