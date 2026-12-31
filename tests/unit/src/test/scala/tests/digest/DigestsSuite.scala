package tests
package digest
import scala.meta.internal.builds.Digest
import scala.meta.internal.builds.Digest.Status.*
import scala.meta.internal.builds.Digests

class DigestsSuite extends BaseTablesSuite {
  def digests: Digests = tables.digests
  test("basic") {
    digests.setStatus("a", Requested)
    assertDiffEqual(
      digests.last().get,
      Digest("a", Requested, time.currentMillis()),
    )
    time.elapseSeconds(1)
    assertDiffEqual(digests.getStatus("a").get, Requested)
    digests.setStatus("a", Installed)
    assertDiffEqual(
      digests.last().get,
      Digest("a", Installed, time.currentMillis()),
    )
    time.elapseSeconds(1)
    assertDiffEqual(digests.getStatus("a").get, Installed)
  }
}
