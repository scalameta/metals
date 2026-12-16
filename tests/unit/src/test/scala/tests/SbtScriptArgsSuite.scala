package tests

import scala.meta.internal.builds.SbtBuildTool

class SbtScriptArgsSuite extends BaseSuite {

  test("path-script-sbt-2") {
    assertEquals(
      SbtBuildTool.scriptArgs(None, Some("/usr/bin/sbt"), isSbt2 = true),
      Some(List("/usr/bin/sbt", "--server")),
    )
  }

  test("path-script-sbt-1") {
    assertEquals(
      SbtBuildTool.scriptArgs(None, Some("/usr/bin/sbt"), isSbt2 = false),
      Some(List("/usr/bin/sbt")),
    )
  }

  test("user-script-sbt-2") {
    assertEquals(
      SbtBuildTool.scriptArgs(
        Some(" /opt/my-sbt "),
        Some("/usr/bin/sbt"),
        isSbt2 = true,
      ),
      Some(List("/opt/my-sbt", "--server")),
    )
  }

  test("user-script-sbt-1") {
    assertEquals(
      SbtBuildTool.scriptArgs(
        Some(" /opt/my-sbt "),
        Some("/usr/bin/sbt"),
        isSbt2 = false,
      ),
      Some(List("/opt/my-sbt")),
    )
  }

  test("blank-user-script") {
    assertEquals(
      SbtBuildTool.scriptArgs(Some(" "), Some("/usr/bin/sbt"), isSbt2 = true),
      None,
    )
  }

  test("no-script") {
    assertEquals(SbtBuildTool.scriptArgs(None, None, isSbt2 = true), None)
  }
}
