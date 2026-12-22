package tests.mbt

import java.net.URI
import java.nio.file.Files
import java.nio.file.Paths

import scala.meta.internal.metals.Directories
import scala.meta.internal.metals.MetalsEnrichments.*
import scala.meta.internal.metals.mbt.GitVCS
import scala.meta.io.AbsolutePath

class GitVCSSrcJarSuite extends munit.FunSuite {
  test("extract-again-after-an-older-extraction") {
    val workspace = AbsolutePath(Files.createTempDirectory("srcjar"))
    val srcJar = workspace.resolve("gen/a.srcjar")
    Files.createDirectories(srcJar.toNIO.getParent)
    val zip = URI.create(s"jar:${srcJar.toURI}")
    val fs = java.nio.file.FileSystems
      .newFileSystem(zip, java.util.Map.of("create", "true"))
    try {
      Files.createDirectories(fs.getPath("a"))
      Files.writeString(fs.getPath("a/A.java"), "package a; class A {}")
      Files.writeString(fs.getPath("a/B.kt"), "package a\nclass B")
    } finally fs.close()
    // An extraction by an older version, which took only the Java file.
    val extractDir = workspace
      .resolve(Directories.dependencies)
      .resolveZipPath(workspace.toNIO.relativize(srcJar.toNIO))
    extractDir.resolve("a/A.java").writeText("package a; class A {}")
    extractDir
      .resolve(".jar.meta")
      .writeText(
        s"${Files.getLastModifiedTime(srcJar.toNIO).toMillis}\n${srcJar.toNIO}"
      )
    val files = GitVCS
      .lsFilesFromSrcJars(Seq(srcJar), workspace)
      .map(blob => Paths.get(blob.path).getFileName.toString)
      .toList
      .sorted
    assertEquals(files, List("A.java", "B.kt"))
  }
}
