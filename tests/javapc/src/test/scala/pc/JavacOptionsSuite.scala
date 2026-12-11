package pc

import javax.tools.ToolProvider

import scala.jdk.CollectionConverters._

import scala.meta.internal.jpc.JavacOptions

import munit.FunSuite
import munit.TestOptions
import org.slf4j.LoggerFactory

class JavacOptionsSuite extends FunSuite {

  private val logger = LoggerFactory.getLogger(getClass)

  private def check(
      name: TestOptions,
      options: List[String],
      expected: List[String],
  ): Unit =
    test(name) {
      val filtered = JavacOptions.dropUnsupported(options, logger)
      assertEquals(filtered, expected)
      // javac must accept the result without throwing "invalid flag"
      ToolProvider
        .getSystemJavaCompiler()
        .getTask(null, null, null, filtered.asJava, null, null)
    }

  check(
    "drops-ecj-flags",
    List(
      "-g", "-err:all", "-err:-serial", "-warn:all", "-warn:-unused",
      "-failOnWarning", "-11", "-Xlint:all", "-Werror", "-nowarn",
    ),
    List("-g", "-Xlint:all", "-Werror", "-nowarn"),
  )

  private val runtimeMajor = Runtime.version().feature().toString
  private val supported = List(
    "-encoding",
    "UTF-8",
    "--release",
    runtimeMajor,
    "--enable-preview",
    "--add-exports",
    "java.base/sun.security.x509=ALL-UNNAMED",
    "--add-exports=java.base/sun.security.util=ALL-UNNAMED",
    "-processor",
    "example.MainProcessor,example.SecondProcessor",
    "-Xlint:deprecation",
    "-ApluginConfig=top",
    "-parameters",
    "-XDcompilePolicy=simple",
  )

  check(
    "keeps-supported-multi-word-and-inline-options",
    supported,
    supported,
  )

  check(
    "drops-dangling-argument-option",
    List("-Xlint:all", "-encoding"),
    List("-Xlint:all"),
  )

  check(
    "keeps-last-bootclasspath-append",
    List("-source", "8", "-target", "8", "-Xbootclasspath/a:/dep"),
    List("-source", "8", "-target", "8", "-Xbootclasspath/a:/dep"),
  )

  check(
    "bootclasspath-append-before-encoding",
    List("-Xbootclasspath/a:/dep", "-encoding", "UTF-8", "-err:all"),
    List("-Xbootclasspath/a:/dep", "-encoding", "UTF-8"),
  )
}
