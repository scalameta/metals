package pc

import java.nio.file.Paths

import scala.jdk.CollectionConverters._

import scala.meta.internal.metals.CompilerOffsetParams
import scala.meta.internal.metals.EmptyCancelToken
import scala.meta.internal.mtags.CommonMtagsEnrichments._
import scala.meta.internal.pc.CompletionItemData

import org.eclipse.lsp4j.CompletionItem
import tests.pc.BaseJavaPCSuite

class CompletionResolveSuite extends BaseJavaPCSuite {

  private def resolve(original: String, label: String): CompletionItem = {
    val (code, offset) = params(original)
    val items = presentationCompiler
      .complete(
        CompilerOffsetParams(
          Paths.get("A.java").toUri,
          code,
          offset,
          EmptyCancelToken,
        )
      )
      .get()
      .getItems
      .asScala
    val item = items
      .find(_.getLabel.startsWith(label))
      .getOrElse(fail(s"no completion item $label in ${items.map(_.getLabel)}"))
    val symbol = item.data.map(_.symbol).getOrElse("")
    presentationCompiler.completionItemResolve(item, symbol).get()
  }

  private def documentation(item: CompletionItem): String =
    Option(item.getDocumentation).map(_.getRight.getValue).getOrElse("")

  test("jdk-method") {
    val item = resolve(
      """|class A {
         |    void run() {
         |        java.util.Collections.emptyLi@@
         |    }
         |}
         |""".stripMargin,
      "emptyList(",
    )
    assertEquals(item.data.map(_.kind), Some(CompletionItemData.JavaKind))
    assert(
      documentation(item).startsWith("Returns an empty list (immutable)."),
      clue(documentation(item)),
    )
  }

  test("local-variable") {
    val item = resolve(
      """|class A {
         |    void run() {
         |        int counter = 1;
         |        count@@
         |    }
         |}
         |""".stripMargin,
      "counter",
    )
    assertEquals(item.data, None)
    assertEquals(documentation(item), "")
  }

  // Integer declares the static `toString(int, int)` and `toString(int)` before
  // the instance `toString()`, so the source order differs from the SemanticDB
  // order, where instance overloads come first.
  test("static-and-instance-overloads") {
    val code =
      """|class A {
         |    void run() {
         |        Integer.toString@@
         |    }
         |}
         |""".stripMargin
    val radix = documentation(resolve(code, "toString(int i, int radix)"))
    assert(
      radix.contains("radix specified by the second argument"),
      clue(radix),
    )
    val single = documentation(resolve(code, "toString(int i)"))
    assert(single.contains("specified integer"), clue(single))
  }
}
