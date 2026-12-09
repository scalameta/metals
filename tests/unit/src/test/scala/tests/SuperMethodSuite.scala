package tests

import scala.meta.internal.implementation.SuperMethodProvider
import scala.meta.internal.implementation.Supermethods
import scala.meta.internal.semanticdb.ClassSignature
import scala.meta.internal.semanticdb.NoType
import scala.meta.internal.semanticdb.SymbolInformation
import scala.meta.internal.semanticdb.TypeRef

class SuperMethodSuite extends BaseSuite {

  test("super method symbol formatting for quick-pick") {
    checkConvert("akka/actor/Actor#preStart().", "akka.actor.Actor#preStart")
    checkConvert(
      "java/lang/Throwable#getMessage().",
      "java.lang.Throwable#getMessage",
    )
    // overloaded method
    checkConvert("a/MultiMethods#check(+3).", "a.MultiMethods#check")
    checkConvert("a/MultiMethods#check(+1).", "a.MultiMethods#check")
    // field
    checkConvert("a/A#zmx.", "a.A#zmx")
    // class inside object
    checkConvert("a/Generic.T#fx().", "a.Generic.T#fx")
  }

  test("java-missing-parent-signature") {
    val method = SymbolInformation(
      symbol = "a/Child#run().",
      kind = SymbolInformation.Kind.METHOD,
      overriddenSymbols = Seq(
        "java/lang/Object#run().",
        "a/Contract#run().",
        "a/Ancestor#run().",
      ),
    )
    val child = SymbolInformation(
      symbol = "a/Child#",
      signature = ClassSignature(
        parents = Seq(
          TypeRef(NoType, "a/Missing#", Nil),
          TypeRef(NoType, "a/Intermediate#", Nil),
        )
      ),
    )
    val intermediate = SymbolInformation(
      symbol = "a/Intermediate#",
      signature = ClassSignature(
        parents = Seq(TypeRef(NoType, "a/Ancestor#", Nil))
      ),
    )
    val symbols =
      Map(child.symbol -> child, intermediate.symbol -> intermediate)
    val provider = new SuperMethodProvider(isJava = true, symbols.get)

    assertEquals(
      provider.findSuperForMethodOrField(method),
      Some("a/Contract#run()."),
    )
  }

  def checkConvert(current: String, converted: String): Unit = {
    assertNoDiff(
      Supermethods.formatMethodSymbolForQuickPick(current),
      converted,
    )
  }
}
