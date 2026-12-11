package tests.codeactions

import java.util.Collections

import scala.meta.internal.metals.MetalsEnrichments.*
import scala.meta.internal.metals.codeactions.ImportMissingSymbol
import scala.meta.internal.metals.codeactions.SourceAddMissingImports
import scala.meta.internal.metals.config.UserConfiguration
import scala.meta.internal.metals.config.WorkspaceSymbolProviderConfig

import org.eclipse.lsp4j.CodeActionContext
import org.eclipse.lsp4j.CodeActionParams
import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.DiagnosticSeverity
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import tests.MbtJsonBuilder
import tests.MbtTestInitializer

class ImportMissingSymbolJavaLspSuite
    extends BaseCodeActionLspSuite(
      "import-missing-symbol-java",
      MbtTestInitializer,
      useMbtLayout = true,
    ) {

  override def userConfig: UserConfiguration =
    super.userConfig.copy(
      presentationCompilerDiagnostics = true,
      workspaceSymbolProvider = WorkspaceSymbolProviderConfig.MBT,
    )

  override protected def toPath(
      fileName: String,
      isSource: Boolean = true,
  ): String =
    if (isSource) s"a/src/main/java/a/$fileName"
    else s"a/$fileName"

  private val onlyImport: org.eclipse.lsp4j.CodeAction => Boolean =
    _.getTitle().startsWith("Import ")

  private val missingPackageCode = "compiler.err.doesnt.exist"

  private def qualifierLayout(input: String): String = {
    val mbt = new MbtJsonBuilder(scalaVersion)
      .addNamespace("a", List("a/src/main/java/**"))
      .build()
    s"""|/.metals/mbt.json
        |$mbt
        |/${toPath("Example.java")}
        |$input
        |/a/src/main/java/first/Factory.java
        |package first;
        |public class Factory {
        |  public static String X;
        |}
        |/a/src/main/java/second/Factory.java
        |package second;
        |public class Factory {
        |  public static String X() { return ""; }
        |  public static String Y;
        |}
        |""".stripMargin
  }

  check(
    "basic",
    """|package a;
       |
       |public class Example {
       |  public static Object now = <<Instant>>.now();
       |}
       |""".stripMargin,
    s"""|${ImportMissingSymbol.title("Instant", "java.time")}
        |""".stripMargin,
    """|package a;
       |
       |import java.time.Instant;
       |
       |public class Example {
       |  public static Object now = Instant.now();
       |}
       |""".stripMargin,
    fileName = "Example.java",
    filterAction = onlyImport,
  )

  check(
    "static-field-qualifier",
    """|package a;
       |
       |public class Example {
       |  String tag = Locale<<.ROOT>>.toLanguageTag();
       |}
       |""".stripMargin,
    ImportMissingSymbol.title("Locale", "java.util"),
    """|package a;
       |
       |import java.util.Locale;
       |
       |public class Example {
       |  String tag = Locale.ROOT.toLanguageTag();
       |}
       |""".stripMargin,
    fileName = "Example.java",
    filterAction = onlyImport,
    awaitDiagnostics = Some(
      _.exists(
        _.getCode.getLeft ==
          "compiler.err.doesnt.exist"
      )
    ),
  )

  check(
    "missing-package-in-import",
    """|package a;
       |
       |import Locale.<<Category>>;
       |
       |public class Example {}
       |""".stripMargin,
    "",
    """|package a;
       |
       |import Locale.Category;
       |
       |public class Example {}
       |""".stripMargin,
    fileName = "Example.java",
    filterAction = onlyImport,
    expectNoDiagnostics = false,
    awaitDiagnostics = Some(
      _.exists(
        _.getCode.getLeft ==
          "compiler.err.doesnt.exist"
      )
    ),
  )

  checkEdit(
    "same-qualifier-different-members",
    qualifierLayout(
      """|package a;
         |public class Example {
         |  int x = Factory<<.X>>.length();
         |  int y = Factory.Y.length();
         |}
         |""".stripMargin
    ),
    "",
    "",
    kind = List(SourceAddMissingImports.kind),
    expectNoDiagnostics = false,
    applyCodeAction = false,
    awaitDiagnostics = Some(
      _.count(_.getCode.getLeft == missingPackageCode) == 2
    ),
  )

  checkEdit(
    "same-qualifier-shared-candidate",
    qualifierLayout(
      """|package a;
         |public class Example {
         |  int x = Factory<<.X>>.length();
         |  int y = Factory.X.length();
         |}
         |""".stripMargin
    ),
    SourceAddMissingImports.title,
    """|package a;
       |
       |import first.Factory;
       |public class Example {
       |  int x = Factory.X.length();
       |  int y = Factory.X.length();
       |}
       |""".stripMargin,
    kind = List(SourceAddMissingImports.kind),
    awaitDiagnostics = Some(
      _.count(_.getCode.getLeft == missingPackageCode) == 2
    ),
  )

  check(
    "static-method-in-field-position",
    """|package a;
       |public class Example {
       |  String tag = Locale<<.getDefault>>.toString();
       |}
       |""".stripMargin,
    "",
    "",
    kind = List(SourceAddMissingImports.kind),
    fileName = "Example.java",
    expectNoDiagnostics = false,
    applyCodeAction = false,
    awaitDiagnostics = Some(_.exists(_.getCode.getLeft == missingPackageCode)),
  )

  check(
    "static-field-in-type-position",
    """|package a;
       |public class Example {
       |  Locale<<.ROOT>> value;
       |}
       |""".stripMargin,
    "",
    "",
    fileName = "Example.java",
    expectNoDiagnostics = false,
    filterAction = onlyImport,
    applyCodeAction = false,
    awaitDiagnostics = Some(_.exists(_.getCode.getLeft == missingPackageCode)),
  )

  check(
    "static-nested-type-as-qualifier",
    """|package a;
       |public class Example {
       |  Object category = Locale<<.Category>>.DISPLAY;
       |}
       |""".stripMargin,
    ImportMissingSymbol.title("Locale", "java.util"),
    "",
    fileName = "Example.java",
    expectNoDiagnostics = false,
    filterAction = onlyImport,
    applyCodeAction = false,
    awaitDiagnostics = Some(_.exists(_.getCode.getLeft == missingPackageCode)),
  )

  check(
    "private-static-member",
    """|package a;
       |public class Example {
       |  String tag = Locale<<.defaultLocale>>.toLanguageTag();
       |}
       |""".stripMargin,
    "",
    "",
    fileName = "Example.java",
    expectNoDiagnostics = false,
    filterAction = onlyImport,
    applyCodeAction = false,
    awaitDiagnostics = Some(_.exists(_.getCode.getLeft == missingPackageCode)),
  )

  test("localized-missing-package") {
    cleanWorkspace()
    val path = toPath("Example.java")
    val input = "class Example { String tag = Locale.ROOT.toLanguageTag(); }"
    val offset = input.indexOf(".ROOT")
    val range = new Range(new Position(0, offset), new Position(0, offset + 5))
    val diagnostic = new Diagnostic(
      range,
      "パッケージLocaleは存在しません",
      DiagnosticSeverity.Error,
      "javac",
      missingPackageCode,
    )
    for {
      _ <- initialize(qualifierLayout(input))
      _ <- server.didOpen(path)
      params = new CodeActionParams(
        server.toPath(path).toTextDocumentIdentifier,
        range,
        new CodeActionContext(Collections.singletonList(diagnostic)),
      )
      actions <- server.fullServer.codeAction(params).asScala
    } yield assertEquals(
      actions.asScala.filter(onlyImport).map(_.getTitle).toList,
      List(ImportMissingSymbol.title("Locale", "java.util")),
    )
  }

  check(
    "generic-field",
    """|package a;
       |
       |public class Example {
       |  private <<ArrayList>><String> items;
       |}
       |""".stripMargin,
    s"""|${ImportMissingSymbol.title("ArrayList", "java.util")}
        |""".stripMargin,
    """|package a;
       |
       |import java.util.ArrayList;
       |
       |public class Example {
       |  private ArrayList<String> items;
       |}
       |""".stripMargin,
    fileName = "Example.java",
    filterAction = onlyImport,
  )

  check(
    "with-existing-import",
    """|package a;
       |
       |import java.util.List;
       |
       |public class Example {
       |  private List<String> names;
       |  private <<ArrayList>><String> items;
       |}
       |""".stripMargin,
    s"""|${ImportMissingSymbol.title("ArrayList", "java.util")}
        |""".stripMargin,
    """|package a;
       |
       |import java.util.ArrayList;
       |import java.util.List;
       |
       |public class Example {
       |  private List<String> names;
       |  private ArrayList<String> items;
       |}
       |""".stripMargin,
    fileName = "Example.java",
    filterAction = onlyImport,
  )

  check(
    "in-method-body",
    """|package a;
       |
       |public class Example {
       |  public Object create() {
       |    return new <<ArrayList>><String>();
       |  }
       |}
       |""".stripMargin,
    s"""|${ImportMissingSymbol.title("ArrayList", "java.util")}
        |""".stripMargin,
    """|package a;
       |
       |import java.util.ArrayList;
       |
       |public class Example {
       |  public Object create() {
       |    return new ArrayList<String>();
       |  }
       |}
       |""".stripMargin,
    fileName = "Example.java",
    filterAction = onlyImport,
  )

  checkNoAction(
    "already-imported",
    """|package a;
       |
       |import java.time.Instant;
       |
       |public class Example {
       |  public static Object now = <<Instant>>.now();
       |}
       |""".stripMargin,
    fileName = "Example.java",
    filterAction = onlyImport,
  )

  checkActionsOnly(
    "non-exact",
    """|package a;
       |
       |public class Example {
       |  public static <<SimpleFileVisit>> visitor = null;
       |}
       |""".stripMargin,
    "",
    fileName = "Example.java",
    filterAction = onlyImport,
  )

  check(
    "import-all",
    """|package a;
       |
       |public class Example {
       |  <<public static Object now = Instant.now();
       |  public static Object list = new ArrayList();>>
       |}
       |""".stripMargin,
    s"""|${ImportMissingSymbol.allSymbolsTitle}
        |${ImportMissingSymbol.title("Instant", "java.time")}
        |${ImportMissingSymbol.title("ArrayList", "java.util")}
        |""".stripMargin,
    """|package a;
       |import java.time.Instant;
       |import java.util.ArrayList;
       |
       |public class Example {
       |  public static Object now = Instant.now();
       |  public static Object list = new ArrayList();
       |}
       |""".stripMargin,
    fileName = "Example.java",
    filterAction = onlyImport,
  )

  check(
    "throws-clause",
    """|package a;
       |
       |public class Example {
       |  public void readFile() throws <<IOException>> {
       |  }
       |}
       |""".stripMargin,
    s"""|${ImportMissingSymbol.title("IOException", "java.io")}
        |""".stripMargin,
    """|package a;
       |
       |import java.io.IOException;
       |
       |public class Example {
       |  public void readFile() throws IOException {
       |  }
       |}
       |""".stripMargin,
    fileName = "Example.java",
    filterAction = onlyImport,
  )

  check(
    "implements-clause",
    """|package a;
       |
       |public class Example implements <<Serializable>> {
       |}
       |""".stripMargin,
    s"""|${ImportMissingSymbol.title("Serializable", "java.io")}
        |""".stripMargin,
    """|package a;
       |
       |import java.io.Serializable;
       |
       |public class Example implements Serializable {
       |}
       |""".stripMargin,
    fileName = "Example.java",
    filterAction = onlyImport,
  )

  check(
    "annotation",
    """|package a;
       |
       |@<<Documented>>
       |public class Example {
       |}
       |""".stripMargin,
    s"""|${ImportMissingSymbol.title("Documented", "java.lang.annotation")}
        |""".stripMargin,
    """|package a;
       |
       |import java.lang.annotation.Documented;
       |
       |@Documented
       |public class Example {
       |}
       |""".stripMargin,
    fileName = "Example.java",
    expectNoDiagnostics = false,
    filterAction = onlyImport,
  )

  check(
    "default-package",
    """|public class Example {
       |  public static Object now = <<Instant>>.now();
       |}
       |""".stripMargin,
    s"""|${ImportMissingSymbol.title("Instant", "java.time")}
        |""".stripMargin,
    """|import java.time.Instant;
       |
       |public class Example {
       |  public static Object now = Instant.now();
       |}
       |""".stripMargin,
    fileName = "Example.java",
    expectNoDiagnostics = false,
    filterAction = onlyImport,
  )

  check(
    "static-nested-type-constructor",
    """|package a;
       |public class Example {
       |  Object value = new Locale<<.Builder>>();
       |}
       |""".stripMargin,
    ImportMissingSymbol.title("Locale", "java.util"),
    """|package a;
       |
       |import java.util.Locale;
       |public class Example {
       |  Object value = new Locale.Builder();
       |}
       |""".stripMargin,
    fileName = "Example.java",
    filterAction = onlyImport,
    awaitDiagnostics = Some(_.exists(_.getCode.getLeft == missingPackageCode)),
  )

  check(
    "generic-static-nested-type-constructor",
    """|package a;
       |public class Example {
       |  Object value = new AbstractMap<<.SimpleEntry>><>("key", "value");
       |}
       |""".stripMargin,
    ImportMissingSymbol.title("AbstractMap", "java.util"),
    """|package a;
       |
       |import java.util.AbstractMap;
       |public class Example {
       |  Object value = new AbstractMap.SimpleEntry<>("key", "value");
       |}
       |""".stripMargin,
    fileName = "Example.java",
    filterAction = onlyImport,
    awaitDiagnostics = Some(_.exists(_.getCode.getLeft == missingPackageCode)),
  )

  checkEdit(
    "inherited-and-hidden-static-fields",
    qualifierLayout(
      """|package a;
         |public class Example {
         |  int x = Hidden<<.X>>.length();
         |  int y = Inherited.X.length();
         |  int z = Indirect.X.length();
         |}
         |""".stripMargin
    ) +
      """|/a/src/main/java/fields/Base.java
         |package fields;
         |class Base {
         |  public static String X;
         |}
         |/a/src/main/java/fields/Inherited.java
         |package fields;
         |public class Inherited extends Base {}
         |/a/src/main/java/fields/Hidden.java
         |package fields;
         |public class Hidden extends Base {
         |  private static String X;
         |}
         |/a/src/main/java/fields/Indirect.java
         |package fields;
         |public class Indirect extends Hidden {}
         |""".stripMargin,
    SourceAddMissingImports.title,
    """|package a;
       |
       |import fields.Inherited;
       |public class Example {
       |  int x = Hidden.X.length();
       |  int y = Inherited.X.length();
       |  int z = Indirect.X.length();
       |}
       |""".stripMargin,
    kind = List(SourceAddMissingImports.kind),
    expectNoDiagnostics = false,
    awaitDiagnostics = Some(
      _.count(_.getCode.getLeft == missingPackageCode) == 3
    ),
  )

  checkEdit(
    "inherited-static-nested-types",
    qualifierLayout(
      """|package a;
         |public class Example {
         |  Hidden<<.X>> hidden;
         |  Indirect.X indirect;
         |  Ambiguous.X ambiguous;
         |  Shared.X shared;
         |}
         |""".stripMargin
    ) +
      """|/a/src/main/java/nested/Hidden.java
         |package nested;
         |class Base { public static class X {} }
         |public class Hidden extends Base { private static class X {} }
         |/a/src/main/java/nested/Indirect.java
         |package nested;
         |public class Indirect extends Hidden {}
         |/a/src/main/java/nested/Ambiguous.java
         |package nested;
         |interface Left { class X {} }
         |interface Other { class X {} }
         |public class Ambiguous implements Left, Other {}
         |/a/src/main/java/nested/Shared.java
         |package nested;
         |interface BranchOne extends Left {}
         |interface BranchTwo extends Left {}
         |public class Shared implements BranchOne, BranchTwo {}
         |""".stripMargin,
    SourceAddMissingImports.title,
    """|package a;
       |
       |import nested.Shared;
       |public class Example {
       |  Hidden.X hidden;
       |  Indirect.X indirect;
       |  Ambiguous.X ambiguous;
       |  Shared.X shared;
       |}
       |""".stripMargin,
    kind = List(SourceAddMissingImports.kind),
    expectNoDiagnostics = false,
    awaitDiagnostics = Some(
      _.count(_.getCode.getLeft == missingPackageCode) == 4
    ),
  )

  private val diamondLayers = (1 to 25).map { layer =>
    val parents =
      if (layer == 1) "Root"
      else s"Left${layer - 1}, Right${layer - 1}"
    s"interface Left$layer extends $parents {}\n" +
      s"interface Right$layer extends $parents {}\n"
  }.mkString

  checkEdit(
    "static-field-through-shared-ancestors",
    qualifierLayout(
      """|package a;
         |public class Example {
         |  int size = Diamond<<.X>>.length();
         |}
         |""".stripMargin
    ) +
      s"""|/a/src/main/java/diamond/Diamond.java
          |package diamond;
          |interface Root { String X = ""; }
          |${diamondLayers}public class Diamond implements Left25, Right25 {}
          |""".stripMargin,
    ImportMissingSymbol.title("Diamond", "diamond"),
    "",
    filterAction = onlyImport,
    expectNoDiagnostics = false,
    applyCodeAction = false,
    awaitDiagnostics = Some(_.exists(_.getCode.getLeft == missingPackageCode)),
  )

  check(
    "var-local",
    """|package a;
       |
       |public class Example {
       |  public void run() {
       |    var list = new <<ArrayList>>();
       |  }
       |}
       |""".stripMargin,
    s"""|${ImportMissingSymbol.title("ArrayList", "java.util")}
        |""".stripMargin,
    """|package a;
       |
       |import java.util.ArrayList;
       |
       |public class Example {
       |  public void run() {
       |    var list = new ArrayList();
       |  }
       |}
       |""".stripMargin,
    fileName = "Example.java",
    expectNoDiagnostics = false,
    filterAction = onlyImport,
  )

}
