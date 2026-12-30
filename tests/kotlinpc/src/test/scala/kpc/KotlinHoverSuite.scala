package kpc

class KotlinHoverSuite extends BaseKotlinPCSuite {

  test("hover-project-function") {
    val hover = pc.hover(at(mainPath, caret(main, "eet(u)"))).get()
    assertNoDiff(hover.get.signature.get, "fun greet(u: User): String")
  }

  test("hover-stdlib-and-type") {
    val hover = pc.hover(at(mainPath, caret(main, "Of(1, 2, 3)"))).get()
    assertNoDiff(
      hover.get.signature.get,
      "fun <T> listOf(vararg elements: T): List<T>",
    )
  }

  test("hover-declaration") {
    val hover = pc.hover(at(modelPath, caret(model, "sAdult"))).get()
    assertNoDiff(hover.get.signature.get, "fun isAdult(): Boolean")
  }
}
