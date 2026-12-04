package scala.meta.internal.metals.testProvider.frameworks

import scala.meta.Lit
import scala.meta.Stat
import scala.meta.Template
import scala.meta.Term
import scala.meta.Tree
import scala.meta.internal.metals.MetalsEnrichments.*
import scala.meta.internal.metals.testProvider.FullyQualifiedName
import scala.meta.internal.metals.testProvider.TestCaseEntry
import scala.meta.internal.metals.testProvider.frameworks.ScalatestStyle.*
import scala.meta.internal.metals.testProvider.frameworks.ScalatestTestFinder.*
import scala.meta.internal.metals.testProvider.frameworks.TreeUtils
import scala.meta.internal.mtags
import scala.meta.internal.parsing.Trees
import scala.meta.internal.semanticdb.ClassSignature
import scala.meta.internal.semanticdb.SymbolInformation
import scala.meta.internal.semanticdb.TextDocument
import scala.meta.internal.semanticdb.TypeRef
import scala.meta.io.AbsolutePath

/**
 * Scalatest finder searches for tests based solely on trees.
 */
class ScalatestTestFinder(
    trees: Trees,
    symbolIndex: mtags.GlobalSymbolIndex,
    textDocument: AbsolutePath => Option[TextDocument],
) {

  def findTests(
      doc: TextDocument,
      path: AbsolutePath,
      suiteName: FullyQualifiedName,
      symbol: mtags.Symbol,
  ): Seq[TestCaseEntry] = {
    val result = for {
      tree <- trees.get(path)
      style <- inferScalatestStyle(doc, symbol)
    } yield findTestLocations(path, style, tree, suiteName)

    result.getOrElse(Vector.empty)
  }

  /**
   * Infer first matching scalatest style for test class.
   * Implementation searches in direct parents and if it's not successful it performs lazy dfs search.
   *
   * @param doc semanticDB of file in which test class is located
   * @param classSymbol symbol of class for which method should infer style
   */
  private def inferScalatestStyle(
      doc: TextDocument,
      classSymbol: mtags.Symbol,
  ): Option[ScalatestStyle] = {
    val parents = doc.symbols.collect {
        // format: off
        case SymbolInformation(symbolValue, _, _, _, _, sig: ClassSignature, _, _, _, _) if symbolValue == classSymbol.value =>
        // format: on
        sig.parents
          .collect { case TypeRef(_, parentSymbol, _) => parentSymbol }
    }.flatten

    def lazySearch = LazyList.from(parents).collect {
      case parentSymbol if !ScalatestStyle.baseSymbols.contains(parentSymbol) =>
        for {
          definition <- symbolIndex.definition(mtags.Symbol(parentSymbol))
          doc <- textDocument(definition.path)
          style <- inferScalatestStyle(doc, mtags.Symbol(parentSymbol))
        } yield style
    }

    parents
      .collectFirst { case ScalatestStyle(style) =>
        style
      }
      .orElse(lazySearch.find(_.isDefined).flatten)
  }
}

object ScalatestTestFinder {
  def findTestLocations(
      path: AbsolutePath,
      style: ScalatestStyle,
      tree: Tree,
      suiteName: FullyQualifiedName,
  ): Vector[TestCaseEntry] =
    TreeUtils.extractTemplateFrom(tree, suiteName.value) match {
      case Some(template) =>
        style match {
          case AnyFunSuite | AnyPropSpec =>
            findAnyFunSuiteTests(path, template, style)

          case AnyWordSpec | AnyFreeSpec =>
            findAnyWordSpecTests(path, template, style)

          case AnyFlatSpec =>
            findAnyFlatSpecTests(path, template)

          case AnyFunSpec =>
            findAnyFunSpecTests(path, template)

          case AnyFeatureSpec =>
            findAnyFeatureSpecTests(path, template)
        }
      case None =>
        Vector.empty
    }

  private def findAnyFeatureSpecTests(
      path: AbsolutePath,
      template: Template,
  ): Vector[TestCaseEntry] = {

    def findScenarios(
        stats: List[Stat],
        namePrefix: String,
    ): List[TestCaseEntry] =
      stats.flatMap {
        case Term.Apply.After_4_6_0(
              appl @ Term.Apply.After_4_6_0(
                Term.Name(opName),
                Term.ArgClause(Lit.String(scenarioName) :: _, _),
              ),
              _,
            ) if AnyFeatureSpec.leafMethods.contains(opName) =>
          val testname = s"Feature: $namePrefix Scenario: $scenarioName"
          TestCaseEntry(testname, appl.pos.toLsp.toLocation(path.toURI)) :: Nil

        case _ =>
          List.empty
      }

    template.body.stats
      .collect {
        case Term.Apply.After_4_6_0(
              Term.Apply.After_4_6_0(
                Term.Name(opName),
                Term.ArgClause(Lit.String(featureName) :: _, _),
              ),
              Term.ArgClause(Term.Block(stats) :: Nil, _),
            ) if AnyFeatureSpec.intermediateMethods.contains(opName) =>
          findScenarios(stats, featureName)
      }
      .flatten
      .toVector

  }

  private def findAnyFunSuiteTests(
      path: AbsolutePath,
      template: Template,
      style: ScalatestStyle,
  ): Vector[TestCaseEntry] = {
    // collect all entries like test("testname") { ... }
    template.body.stats.collect {
      // format: off
      case Term.Apply.After_4_6_0(appl @ Term.Apply.After_4_6_0(Term.Name(funName), Term.ArgClause(Lit.String(testname) :: _, _)), _)
          if style.leafMethods.contains(funName) =>
      // format: on
        TestCaseEntry(testname, appl.pos.toLsp.toLocation(path.toURI))
    }.toVector
  }

  /**
   * AnyWordSpec can contain multiple "descriptions" like "A Set" when { "empty" should { "real test" in { ... } } }
   */
  private def findAnyWordSpecTests(
      path: AbsolutePath,
      template: Template,
      style: ScalatestStyle,
  ): Vector[TestCaseEntry] = {

    def loop(
        stats: List[Stat],
        namePrefix: List[String],
        acc: List[TestCaseEntry],
    ): List[TestCaseEntry] =
      stats.flatMap {
        // format: off
        // gather intermediate name parts
        case Term.ApplyInfix.After_4_6_0(Lit.String(lhs), Term.Name(infixOp), _, Term.ArgClause(List(Term.Block(stats)), _))
          if style.intermediateMethods.contains(infixOp) =>
        // format: on
          val newNamePrefix =
            if (infixOp != "-") namePrefix :+ lhs :+ infixOp
            else namePrefix :+ lhs
          loop(stats, newNamePrefix, acc)

        // format: off
        // gather leaf name part and collect test entry
        case Term.ApplyInfix.After_4_6_0(lhs: Lit.String, Term.Name(infixOp), _, _)
          if style.leafMethods.contains(infixOp) =>
        // format: on
          val testname = namePrefix.appended(lhs.value).mkString(" ")
          TestCaseEntry(testname, lhs.pos.toLsp.toLocation(path.toURI)) :: acc

        case _ =>
          acc
      }

    loop(template.body.stats, Nil, Nil).toVector
  }

  /**
   * AnyFlatSpec can start with optional name prefix which will be substituted for all subsequent "it" calls.
   */
  private def findAnyFlatSpecTests(
      path: AbsolutePath,
      template: Template,
  ): Vector[TestCaseEntry] = {
    val (result, _) = template.body.stats.foldLeft(
      (List.empty[TestCaseEntry], Option.empty[String])
    ) { case ((acc, namePrefix), stat) =>
      stat match {
        // format: off
        // behavior of "An empty Set"
        case Term.ApplyInfix.After_4_6_0(Term.Name("behavior"), Term.Name("of"), _, Term.ArgClause(List(Lit.String(newPrefix)), _)) =>
          (acc, Some(newPrefix))
        // format: on

        // behavior.of("An empty Set") - alternative style for behavior of "An empty Set"
        case Term.Apply.After_4_6_0(
              Term.Select(Term.Name("behavior"), Term.Name("of")),
              Term.ArgClause(List(Lit.String(newPrefix)), _),
            ) =>
          (acc, Some(newPrefix))

        // format: off
        // "An empty Set" should "have size 0" in { ... }
        case Term.ApplyInfix.After_4_6_0(appl @ Term.ApplyInfix.After_4_6_0(Lit.String(newPrefix), Term.Name(infixOp), _, Term.ArgClause(List(Lit.String(right)), _)), _: Term.Name, _, _) =>
        // format: on
          val testname = s"$newPrefix $infixOp $right"
          val test =
            TestCaseEntry(testname, appl.pos.toLsp.toLocation(path.toURI))
          (test :: acc, Some(newPrefix))

        // format: off
        // it should "have size 0" in { ... } - replace it with encountered name or leave empty
        case Term.ApplyInfix.After_4_6_0(appl @ Term.ApplyInfix.After_4_6_0(Term.Name("it") | Term.Name("ignore"), Term.Name(infixOp), _, Term.ArgClause(List(Lit.String(right)), _)), _: Term.Name, _, _) =>
        // format: on
          val prefix = namePrefix.fold("")(_ + " ")
          val testname = s"$prefix$infixOp $right"
          val test =
            TestCaseEntry(testname, appl.pos.toLsp.toLocation(path.toURI))
          (test :: acc, namePrefix)
        case _ => (acc, namePrefix)
      }
    }
    result.toVector
  }

  /**
   * Similar to the AnyWordSpec, but it's not a infix style
   * describe("A Set") { describe("when empty") { it("should have size 0") { ... } } }
   */
  private def findAnyFunSpecTests(
      path: AbsolutePath,
      template: Template,
  ): Vector[TestCaseEntry] = {

    def loop(
        stats: List[Stat],
        sharedPrefix: List[String],
        acc: List[TestCaseEntry],
    ): List[TestCaseEntry] = {
      lazy val prefix = sharedPrefix.mkString(" ")
      stats.flatMap {
        // format: off
        // gather name part from describe
        case Term.Apply.After_4_6_0(Term.Apply.After_4_6_0(Term.Name("describe") | Term.Name("ignore"), Term.ArgClause((prefix: Lit.String) :: Nil, _)), Term.ArgClause((block: Term.Block) :: Nil, _)) =>
        // format: on
          (acc, sharedPrefix :+ prefix.value)
          loop(block.stats, sharedPrefix :+ prefix.value, acc)

        // format: off
        // collect test entry from it
        case Term.Apply.After_4_6_0(appl @ Term.Apply.After_4_6_0(Term.Name("it"), Term.ArgClause((name: Lit.String) :: Nil, _)), _) =>
        // format: on
          val testname =
            if (prefix.isEmpty) name.value else s"$prefix ${name.value}"
          val test =
            TestCaseEntry(testname, appl.pos.toLsp.toLocation(path.toURI))
          test :: acc

        case _ =>
          acc
      }
    }
    loop(template.body.stats, Nil, Nil).toVector
  }

}

sealed trait ScalatestStyle {
  def symbols: Set[String]
  def intermediateMethods: Set[String] = Set.empty
  def leafMethods: Set[String] = Set.empty
}

object ScalatestStyle {
  private val styles: Vector[ScalatestStyle] =
    Vector(
      AnyFunSuite,
      AnyPropSpec,
      AnyFlatSpec,
      AnyFunSpec,
      AnyWordSpec,
      AnyFreeSpec,
      AnyFeatureSpec,
    )

  val baseSymbols: Set[String] = styles.flatMap(_.symbols).toSet

  def unapply(symbol: String): Option[ScalatestStyle] =
    styles.find(_.symbols.contains(symbol))

  case object AnyFunSuite extends ScalatestStyle {
    val symbols: Set[String] = Set(
      "org/scalatest/funsuite/AnyFunSuite#",
      "org/scalatest/funsuite/AnyFunSuiteLike#",
      "org/scalatest/funsuite/FixtureAnyFunSuiteLike#",
      "org/scalatest/funsuite/FixtureAnyFunSuite#",
    )
    override val leafMethods: Set[String] = Set("test", "ignore")
  }

  case object AnyPropSpec extends ScalatestStyle {
    val symbols: Set[String] = Set(
      "org/scalatest/propspec/AnyPropSpec#",
      "org/scalatest/propspec/AnyPropSpecLike#",
      "org/scalatest/propspec/FixtureAnyPropSpecLike#",
      "org/scalatest/propspec/FixtureAnyPropSpec#",
    )
    override val leafMethods: Set[String] = Set("property", "ignore")
  }

  case object AnyFlatSpec extends ScalatestStyle {
    val symbols: Set[String] = Set(
      "org/scalatest/flatspec/AnyFlatSpec#",
      "org/scalatest/flatspec/AnyFlatSpecLike#",
      "org/scalatest/flatspec/FixtureAnyFlatSpecLike#",
      "org/scalatest/flatspec/FixtureAnyFlatSpec#",
    )
  }

  case object AnyFunSpec extends ScalatestStyle {
    val symbols: Set[String] = Set(
      "org/scalatest/funspec/AnyFunSpec#",
      "org/scalatest/funspec/AnyFunSpecLike#",
      "org/scalatest/funspec/FixtureAnyFunSpecLike#",
      "org/scalatest/funspec/FixtureAnyFunSpec#",
      "org/scalatest/funspec/PathAnyFunSpec#",
      "org/scalatest/funspec/PathAnyFunSpecLike#",
    )
  }

  case object AnyWordSpec extends ScalatestStyle {
    val symbols: Set[String] = Set(
      "org/scalatest/wordspec/AnyWordSpec#",
      "org/scalatest/wordspec/AnyWordSpecLike#",
      "org/scalatest/wordspec/AsyncWordSpec#",
      "org/scalatest/wordspec/AsyncWordSpecLike#",
      "org/scalatest/wordspec/FixtureAnyWordSpec#",
      "org/scalatest/wordspec/FixtureAnyWordSpecLike#",
      "org/scalatest/wordspec/FixtureAsyncWordSpec#",
      "org/scalatest/wordspec/FixtureAsyncWordSpecLike#",
    )
    override val intermediateMethods: Set[String] =
      Set("when", "should", "must", "can", "which")
    override val leafMethods: Set[String] = Set("in", "ignore")
  }

  case object AnyFreeSpec extends ScalatestStyle {
    val symbols: Set[String] = Set(
      "org/scalatest/freespec/AnyFreeSpec#",
      "org/scalatest/freespec/AnyFreeSpecLike#",
      "org/scalatest/freespec/FixtureAnyFreeSpecLike#",
      "org/scalatest/freespec/FixtureAnyFreeSpec#",
      "org/scalatest/freespec/PathAnyFreeSpec#",
      "org/scalatest/freespec/PathAnyFreeSpecLike#",
    )
    override val intermediateMethods: Set[String] = Set("-")
    override val leafMethods: Set[String] = Set("in", "ignore")
  }

  case object AnyFeatureSpec extends ScalatestStyle {
    val symbols: Set[String] = Set(
      "org/scalatest/featurespec/AnyFeatureSpec#",
      "org/scalatest/featurespec/AnyFeatureSpecLike#",
      "org/scalatest/featurespec/AsyncFeatureSpec#",
      "org/scalatest/featurespec/AsyncFeatureSpecLike#",
      "org/scalatest/featurespec/FixtureAnyFeatureSpec#",
      "org/scalatest/featurespec/FixtureAnyFeatureSpecLike#",
      "org/scalatest/featurespec/FixtureAsyncFeatureSpec#",
      "org/scalatest/featurespec/FixtureAsyncFeatureSpecLike#",
    )
    override val intermediateMethods: Set[String] = Set("Feature")
    override val leafMethods: Set[String] = Set("Scenario")
  }
}
