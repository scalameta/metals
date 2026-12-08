package tests

import scala.meta.internal.metals.Fingerprint
import scala.meta.internal.metals.MutableMd5Fingerprints
import scala.meta.internal.mtags.MD5

class FingerprintSnapshotsSuite extends BaseTablesSuite {
  test("repeated-source-snapshots") {
    val snapshots = new MutableMd5Fingerprints
    val path = workspace.resolve("Source.java")
    val original = "class Source {}"
    val updated = "class Source { int value; }"
    val first = snapshots.add(path, original)
    snapshots.add(path, original)
    val second = snapshots.add(path, updated)
    snapshots.add(path, original)

    assertEquals(
      snapshots.getAllFingerprints()(path),
      List(first, first, second, first),
    )
    assertEquals(snapshots.lookupText(path, first.md5), Some(original))
    assertEquals(snapshots.getAllFingerprints()(path), List(first))
  }

  test("restore-source-snapshots") {
    val path = workspace.resolve("Source.java")
    val original = "class Source {}"
    val updated = "class Source { int value; }"
    val first = Fingerprint(original, MD5.compute(original))
    val second = Fingerprint(updated, MD5.compute(updated))
    tables.fingerprints.save(Map(path -> List(first, second, first)))

    val restored = new MutableMd5Fingerprints
    restored.addAll(tables.fingerprints.load())

    assertEquals(
      restored.getAllFingerprints()(path).groupMapReduce(_.md5)(_ => 1)(_ + _),
      Map(first.md5 -> 2, second.md5 -> 1),
    )
    assertEquals(restored.lookupText(path, second.md5), Some(updated))
  }
}
