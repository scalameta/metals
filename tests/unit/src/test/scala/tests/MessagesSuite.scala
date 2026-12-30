package tests

import scala.meta.internal.metals.BuildInfo as V
import scala.meta.internal.metals.Messages

class MessagesSuite extends BaseSuite {

  test("import-out-of-memory-bazel") {
    assertDiffEqual(
      Messages.ImportOutOfMemory
        .params(8600, isBazel = true, maxHeapBytes = 8L * 1024 * 1024 * 1024)
        .getMessage(),
      "Metals ran out of memory while importing the build (MBT namespaces: 8600, maximum heap size 8192 MB)." +
        " Narrow `targets:` in your Bazel project view or increase the heap size with `-Xmx` in the Metals" +
        " server properties (`metals.serverProperties` in VS Code), which requires restarting Metals.",
    )
  }

  test("future-single") {
    assertDiffEqual(
      Messages.FutureScalaVersion.message(Set("2.13.50")),
      "You are using Scala version 2.13.50, which is not yet supported in this version of Metals." +
        s" Please downgrade to Scala version ${V.scala213} for the moment until the new Metals release.",
    )
  }

  test("unspported-single") {
    assertDiffEqual(
      Messages.UnsupportedScalaVersion.message(Set("2.12.4")),
      "You are using Scala version 2.12.4, which is not supported in this version of Metals." +
        s" Please upgrade to Scala version ${V.scala212}.",
    )
  }

  test("unspported-multiple") {
    assertDiffEqual(
      Messages.UnsupportedScalaVersion.message(Set("2.12.4", "2.12.8")),
      "You are using Scala versions 2.12.4, 2.12.8, which are not supported in this version of Metals." +
        s" Please upgrade to Scala version ${V.scala212}.",
    )
  }

  test("unspported-multiple2") {
    assertDiffEqual(
      Messages.UnsupportedScalaVersion
        .message(Set("2.11.9", "2.12.2", "2.12.1")),
      "You are using Scala versions 2.11.9, 2.12.1, 2.12.2, which are not supported in this version of Metals." +
        s" Please upgrade to Scala version ${V.scala212} or alternatively to legacy Scala 2.11.12.",
    )
  }
}
