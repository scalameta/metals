package tests

import scala.meta.internal.metals.ChosenBuildTool

class ChosenBuildToolSuite extends BaseTablesSuite {
  def buildTool: ChosenBuildTool = tables.buildTool
  test("basic") {
    assert(buildTool.selectedBuildTool().isEmpty)
    buildTool.chooseBuildTool("sbt")
    assertDiffEqual(
      buildTool.selectedBuildTool().get,
      "sbt",
    )
    // a new instance has no cached selection, so this reads the database
    val persisted = new ChosenBuildTool(() => tables.connect())
    assertDiffEqual(
      persisted.selectedBuildTool().get,
      "sbt",
    )
  }
}
