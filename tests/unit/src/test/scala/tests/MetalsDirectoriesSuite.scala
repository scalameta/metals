package tests

import java.nio.file.Paths

import scala.util.Properties
import scala.util.control.NonFatal

import scala.meta.internal.metals.MetalsDirectories

class MetalsDirectoriesSuite extends BaseSuite {

  test("shared-indices-directory") {
    val home = sys.props("user.home")
    val expected =
      if (Properties.isWin) Paths.get(sys.env("APPDATA"), "metals", "data")
      else if (Properties.isMac)
        Paths.get(home, "Library", "Application Support", "metals")
      else
        sys.env
          .get("XDG_DATA_HOME")
          .filter(_.nonEmpty)
          .map(Paths.get(_, "metals"))
          .getOrElse(Paths.get(home, ".local", "share", "metals"))
    assertEquals(MetalsDirectories.getMetalsDirectory.toNIO, expected)
  }

  test("jni-failure-is-recoverable") {
    val failure = intercept[IllegalStateException] {
      MetalsDirectories.recoverable[String](
        throw new UnsatisfiedLinkError("csjniutils.dll")
      )
    }
    assert(NonFatal(failure))
    assert(failure.getCause.isInstanceOf[UnsatisfiedLinkError])
  }
}
