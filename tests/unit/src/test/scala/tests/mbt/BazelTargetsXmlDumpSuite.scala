package tests.mbt

import scala.meta.internal.metals.mbt.importer.BazelTargetsXmlDump

import munit.FunSuite

class BazelTargetsXmlDumpSuite extends FunSuite {

  test("external-deps-transitive") {
    val xml =
      """|<query version="2">
         |  <rule class="java_library" name="//app:app">
         |    <rule-input name="//app:App.java"/>
         |    <rule-input name="//mid:mid"/>
         |    <rule-input name="@@bazel_tools//tools/jdk:current_java_runtime"/>
         |  </rule>
         |  <rule class="java_library" name="//mid:mid">
         |    <rule-input name="//core:core"/>
         |    <rule-input name="@maven//:org_slf4j_slf4j_api"/>
         |  </rule>
         |  <rule class="java_library" name="//core:core">
         |    <rule-input name="//core:Core.java"/>
         |    <rule-input name="@maven//:com_google_guava_guava"/>
         |  </rule>
         |  <rule class="jvm_import" name="@maven//:com_google_guava_guava">
         |    <rule-input name="@maven//:com_google_j2objc_j2objc_annotations"/>
         |  </rule>
         |  <source-file name="//app:App.java"/>
         |  <source-file name="//core:Core.java"/>
         |</query>""".stripMargin

    val dump = new BazelTargetsXmlDump(xml)
    val externalDeps =
      dump.externalDepsByTarget(List("//app:app", "//mid:mid", "//core:core"))

    val core = List(
      "@maven//:com_google_guava_guava",
      "@maven//:com_google_j2objc_j2objc_annotations",
    )
    val mid = core :+ "@maven//:org_slf4j_slf4j_api"
    assertEquals(externalDeps("//core:core"), core)
    assertEquals(externalDeps("//mid:mid"), mid)
    assertEquals(externalDeps("//app:app"), mid)
  }

  test("external-deps-skip-visibility-and-licenses") {
    val xml =
      """|<query version="2">
         |  <rule class="java_library" name="//:app">
         |    <list name="deps">
         |      <label value="//:gson"/>
         |      <label value="@dep//:lib"/>
         |    </list>
         |    <list name="applicable_licenses">
         |      <label value="@rules_java//:license"/>
         |    </list>
         |    <rule-input name="//:gson"/>
         |    <rule-input name="@dep//:lib"/>
         |    <rule-input name="@rules_java//:license"/>
         |  </rule>
         |  <rule class="java_import" name="//:gson">
         |    <list name="jars">
         |      <label value="@gson_jar//file:file"/>
         |    </list>
         |    <rule-input name="@gson_jar//file:file"/>
         |  </rule>
         |  <rule class="java_library" name="@dep//:lib">
         |    <list name="visibility">
         |      <label value="@dep//sub:__subpackages__"/>
         |      <label value="@dep//other:__pkg__"/>
         |    </list>
         |  </rule>
         |</query>""".stripMargin

    val dump = new BazelTargetsXmlDump(xml)
    val externalDeps = dump.externalDepsByTarget(List("//:app"))
    assertEquals(
      externalDeps("//:app"),
      List("@dep//:lib", "@gson_jar//file:file"),
    )
  }

  test("reachable-imports-and-missing-targets") {
    val xml =
      """|<query version="2">
         |  <rule class="scala_library" name="//app:app">
         |    <rule-input name="//mid:mid"/>
         |  </rule>
         |  <rule class="scala_library" name="//mid:mid">
         |    <rule-input name="//third_party:mylib"/>
         |  </rule>
         |  <rule class="scala_import" name="//third_party:mylib">
         |    <rule-input name="//third_party:myother"/>
         |  </rule>
         |  <rule class="java_import" name="//third_party:myother"/>
         |</query>""".stripMargin

    val dump = new BazelTargetsXmlDump(xml)
    val imports = Set("//third_party:mylib", "//third_party:myother")
    val reachable = dump.reachableLabelsMatching(
      List("//app:app", "//third_party:mylib", "//missing:target")
    )(imports.contains)

    assertEquals(reachable("//app:app"), imports.toList.sorted)
    assertEquals(
      reachable("//third_party:mylib"),
      List("//third_party:myother"),
    )
    assertEquals(reachable("//missing:target"), Nil)
  }

  test("deep-chain-with-many-leaves") {
    val core = 5000
    val leaves = 20000
    val sb = new StringBuilder("<query version=\"2\">\n")
    for (i <- 0 until core) {
      sb.append(s"""<rule class="java_library" name="//core:c$i">""")
      if (i > 0) sb.append(s"""<rule-input name="//core:c${i - 1}"/>""")
      else sb.append("""<rule-input name="@maven//:dep"/>""")
      sb.append("</rule>\n")
    }
    for (i <- 0 until leaves) {
      sb.append(
        s"""<rule class="java_library" name="//leaves:l$i"><rule-input name="//core:c${core - 1}"/></rule>\n"""
      )
    }
    sb.append("</query>")
    val dump = new BazelTargetsXmlDump(sb.toString)
    val targets =
      // Query the top of the chain first, so the traversal has to walk the
      // whole chain at once instead of reusing memoized results.
      (0 until core).reverse.map(i => s"//core:c$i").toList ++
        (0 until leaves).map(i => s"//leaves:l$i")
    val externalDeps = dump.externalDepsByTarget(targets)
    assertEquals(externalDeps.size, core + leaves)
    assert(externalDeps.values.forall(_ == List("@maven//:dep")))
  }
}
