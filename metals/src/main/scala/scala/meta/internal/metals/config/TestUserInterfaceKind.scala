package scala.meta.internal.metals.config

enum TestUserInterfaceKind(name: String) {
  case CodeLenses extends TestUserInterfaceKind("code lenses")
  case TestExplorer extends TestUserInterfaceKind("test explorer")

  override def toString: String = name
}
