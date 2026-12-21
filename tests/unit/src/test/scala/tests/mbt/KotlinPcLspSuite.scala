package tests.mbt

import java.nio.file.Files
import java.nio.file.Path
import javax.tools.ToolProvider

import scala.meta.internal.metals.Compilers
import scala.meta.internal.metals.InitializationOptions
import scala.meta.internal.metals.MetalsEnrichments.*
import scala.meta.internal.metals.config.ReferenceProviderConfig
import scala.meta.internal.metals.config.UserConfiguration
import scala.meta.internal.metals.config.WorkspaceSymbolProviderConfig
import scala.meta.internal.metals.mbt.MbtBuild
import scala.meta.internal.metals.mbt.MbtBuildServer

import ch.epfl.scala.bsp4j.BuildTargetIdentifier
import ch.epfl.scala.bsp4j.CompileReport
import coursierapi.Dependency
import org.eclipse.lsp4j as l
import tests.BuildInfo

class KotlinPcLspSuite
    extends tests.BaseLspSuite("kotlin-pc", tests.MbtTestInitializer) {

  override def beforeAll(): Unit = {
    System.setProperty(
      "metals.kotlin-pc-classpath",
      BuildInfo.kotlinPcClasspath,
    )
    super.beforeAll()
  }

  override def afterAll(): Unit = {
    super.afterAll()
    System.clearProperty("metals.kotlin-pc-classpath")
  }

  // The server reads the initialization options in `super.beforeEach`.
  override def beforeEach(context: BeforeEach): Unit = {
    definitionIndexStrategy =
      if (context.test.name.endsWith("-sources")) "sources" else "classpath"
    super.beforeEach(context)
    client.showMessageRequestHandler = { params =>
      if (params.getMessage.contains("needs to be re-imported"))
        Some(new l.MessageActionItem("Not now"))
      else None
    }
  }

  override def userConfig: UserConfiguration = super.userConfig.copy(
    workspaceSymbolProvider = WorkspaceSymbolProviderConfig.MBT,
    preferredBuildServer = Some(MbtBuildServer.name),
  )

  private var definitionIndexStrategy = "classpath"
  override protected def initializationOptions: Option[InitializationOptions] =
    Some(
      tests.TestingServer.TestDefault.copy(
        definitionIndexStrategy = Some(definitionIndexStrategy)
      )
    )

  /** The file name and the declaration line of each definition location. */
  private def definitionLines(file: String, query: String) =
    server.definitionSubstringQuery(file, query).map { locations =>
      locations.map { l =>
        val path = l.getUri.toAbsolutePath
        val line = path
          .toInputFromBuffers(server.buffers)
          .text
          .linesIterator
          .drop(l.getRange.getStart.getLine)
          .next()
        s"${path.filename}: ${line.trim}"
      }
    }

  private val model = "app/src/main/kotlin/a/Model.kt"
  private val main = "app/src/main/kotlin/a/Main.kt"
  private val mainText =
    """|package a
       |
       |fun main() {
       |  val msg = greet(User("Ann"))
       |  println(msg)
       |}
       |""".stripMargin

  test("hover-definition-completion") {
    cleanWorkspace()
    for {
      _ <- initialize(
        s"""|/.metals/mbt.json
            |{ "namespaces": { "app": { "sources": ["**"] } } }
            |/$model
            |package a
            |
            |data class User(val name: String)
            |
            |fun greet(u: User): String = "Hi " + u.name
            |/$main
            |$mainText""".stripMargin
      )
      _ <- server.didOpen(main)
      hover <- server.hover(
        main,
        mainText.replace("greet(User", "gr@@eet(User"),
        server.workspace,
      )
      _ = assertNoDiff(
        hover,
        """|```kotlin
           |fun greet(u: User): String
           |```
           |""".stripMargin,
      )
      locations <- server.definitionSubstringQuery(main, "gr@@eet(User")
      _ = assertEquals(
        locations.map(_.getUri.stripPrefix(server.workspace.toURI.toString)),
        List(model),
      )
      _ <- server.didChange(main)(
        _.replace("println(msg)", "println(msg.substringB)")
      )
      completions <- server.completionList(main, "msg.substringB@@)")
      _ = assertEquals(
        completions.getItems.asScala.map(_.getLabel).toList,
        List("substringBefore", "substringBeforeLast"),
      )
    } yield ()
  }

  test("diagnostics-on-change") {
    cleanWorkspace()
    for {
      _ <- initialize(
        s"""|/.metals/mbt.json
            |{ "namespaces": { "app": { "sources": ["**"] } } }
            |/$model
            |package a
            |
            |data class User(val name: String)
            |
            |fun greet(u: User): String = "Hi " + u.name
            |/$main
            |$mainText""".stripMargin
      )
      _ <- server.didChangeConfiguration(
        userConfig.copy(presentationCompilerDiagnostics = true).toString
      )
      _ <- server.didOpen(main)
      _ <- server.didChange(main)(_.replace("User(\"Ann\")", "42"))
      broken = client.pathDiagnostics(main)
      _ <- server.didChange(main)(_.replace("42", "User(\"Ann\")"))
    } yield {
      assertNoDiff(
        broken,
        """|app/src/main/kotlin/a/Main.kt:4:19: error: Argument type mismatch: actual type is 'Int', but 'User' was expected.
           |  val msg = greet(42)
           |                  ^^
           |""".stripMargin,
      )
      assertNoDiff(client.pathDiagnostics(main), "")
    }
  }

  test("kotlinc-options") {
    cleanWorkspace()
    val optIn = "app/src/main/kotlin/a/OptIn.kt"
    for {
      _ <- initialize(
        s"""|/.metals/mbt.json
            |{ "namespaces": { "app": {
            |  "sources": ["**"],
            |  "kotlincOptions": ["-opt-in=a.Exp"]
            |} } }
            |/$optIn
            |package a
            |
            |@RequiresOptIn(level = RequiresOptIn.Level.ERROR)
            |annotation class Exp
            |
            |@Exp fun exp(): Int = 1
            |fun use(): Int = exp()
            |""".stripMargin
      )
      _ <- server.didChangeConfiguration(
        userConfig.copy(presentationCompilerDiagnostics = true).toString
      )
      _ <- server.didOpen(optIn)
      _ <- server.didChange(optIn)(_.replace("= exp()", "= \"\" + exp()"))
      withOptIn = client.pathDiagnostics(optIn)
      _ = Files.writeString(
        workspace.resolve(".metals/mbt.json").toNIO,
        """{ "namespaces": { "app": { "sources": ["**"] } } }""",
      )
      _ <- server.didChangeWatchedFiles(".metals/mbt.json")
      _ <- server.didChange(optIn)(_.replace("= \"\" + exp()", "= exp()"))
    } yield {
      assertNoDiff(
        withOptIn,
        """|app/src/main/kotlin/a/OptIn.kt:7:18: error: Return type mismatch: expected 'Int', actual 'String'.
           |fun use(): Int = "" + exp()
           |                 ^^^^^^^^^^
           |""".stripMargin,
      )
      assertNoDiff(
        client.pathDiagnostics(optIn),
        """|app/src/main/kotlin/a/OptIn.kt:7:18: error: This declaration needs opt-in. Its usage must be marked with '@a.Exp' or '@OptIn(a.Exp::class)'
           |fun use(): Int = exp()
           |                 ^^^
           |""".stripMargin,
      )
    }
  }

  test("download-starts-at-indexing") {
    cleanWorkspace()
    for {
      _ <- initialize(
        s"""|/.metals/mbt.json
            |{ "namespaces": { "app": { "sources": ["**"] } } }
            |/$main
            |$mainText""".stripMargin
      )
      _ <- server.server.indexingPromise.future
      // No Kotlin file is open and no Kotlin request was made yet.
      job = server.server.embedded.kotlinPrefetchJob
      _ = assert(job.isDefined, "indexing did not start the Kotlin download")
      _ <- job.get
    } yield ()
  }

  test("no-download-without-kotlin-sources") {
    cleanWorkspace()
    for {
      _ <- initialize(
        """|/.metals/mbt.json
           |{ "namespaces": { "app": { "sources": ["**"] } } }
           |/app/src/main/java/a/A.java
           |package a;
           |public class A {}
           |""".stripMargin
      )
      _ <- server.server.indexingPromise.future
      _ = assertEquals(server.server.embedded.kotlinPrefetchJob, None)
    } yield ()
  }

  // Compiles `l.Lib.v()`, which returns `returnType`, into `classes`.
  private def compileLib(classes: Path, returnType: String, value: String) = {
    val java = Files.createTempDirectory("kotlin-lib-src").resolve("Lib.java")
    Files.writeString(
      java,
      s"package l; public class Lib { public static $returnType v() { return $value; } }",
    )
    val exit = ToolProvider
      .getSystemJavaCompiler()
      .run(null, null, null, "-d", classes.toString, java.toString)
    assertEquals(exit, 0)
  }

  test("restart-after-dependency-compile") {
    cleanWorkspace()
    val classes = Files.createTempDirectory("kotlin-lib-classes")
    compileLib(classes, "int", "1")
    val useText =
      """|package a
         |
         |import l.Lib
         |
         |fun use() {
         |  val x = Lib.v()
         |}
         |""".stripMargin
    val use = "app/src/main/kotlin/a/Use.kt"
    def hoverX() =
      server.hover(use, useText.replace("val x", "val @@x"), server.workspace)
    for {
      _ <- initialize(
        s"""|/.metals/mbt.json
            |{
            |  "dependencyModules": [ { "id": "l:lib:1", "jar": "${classes.toUri}" } ],
            |  "namespaces": {
            |    "lib": { "sources": ["lib/**"] },
            |    "app": {
            |      "sources": ["app/**"],
            |      "dependsOn": ["lib"],
            |      "dependencyModules": ["l:lib:1"]
            |    }
            |  }
            |}
            |/lib/src/main/java/l/Placeholder.java
            |package l;
            |class Placeholder {}
            |/$use
            |$useText""".stripMargin
      )
      _ <- server.didOpen(use)
      hover <- hoverX()
      _ = assertNoDiff(
        hover,
        """|```kotlin
           |val x: Int
           |```
           |""".stripMargin,
      )
      _ = compileLib(classes, "String", "\"1\"")
      // A failed compile of `app` makes its Scala outline state skip the
      // restart; the Kotlin compiler must restart anyway.
      _ = server.server.compilers.didCompile(
        new CompileReport(
          new BuildTargetIdentifier(MbtBuild.namespaceTargetId("app")),
          1,
          0,
        )
      )
      _ = server.server.compilers.didCompile(
        new CompileReport(
          new BuildTargetIdentifier(MbtBuild.namespaceTargetId("lib")),
          0,
          0,
        )
      )
      hover <- hoverX()
      _ = assertNoDiff(
        hover,
        """|```kotlin
           |val x: String?
           |```
           |""".stripMargin,
      )
    } yield ()
  }

  private val greeter = "app/src/main/java/a/Greeter.java"
  private val javaAndKotlinCallers =
    s"""|/.metals/mbt.json
        |{ "namespaces": { "app": { "sources": ["**"] } } }
        |/$greeter
        |package a;
        |public class Greeter {
        |  public static String greet() { return "hi"; }
        |}
        |/app/src/main/java/a/Caller.java
        |package a;
        |class Caller {
        |  String call() { return Greeter.greet(); }
        |}
        |/app/src/main/kotlin/a/Use.kt
        |package a
        |
        |fun use() = Greeter.greet()
        |""".stripMargin

  test("references-skip-kotlin-files") {
    cleanWorkspace()
    for {
      _ <- initialize(javaAndKotlinCallers)
      _ <- server.didChangeConfiguration(
        userConfig
          .copy(referenceProvider = ReferenceProviderConfig.MBT)
          .toString
      )
      _ <- server.didOpen(greeter)
      locations <- server.referencesSubquery(greeter, "gr@@eet()")
    } yield {
      // Reference search reads Java and Scala files only.
      assertEquals(
        locations
          .map(l =>
            s"${l.getUri.toAbsolutePath.filename}:${l.getRange.getStart.getLine}"
          )
          .sorted,
        List("Caller.java:2", "Greeter.java:2"),
      )
      val kotlinCompilers = server.server.compilers.jcache.keySet.asScala
        .collect {
          case k: Compilers.PresentationCompilerKey.KotlinBuildTarget => k
        }
      assertEquals(kotlinCompilers.toList, Nil)
    }
  }

  test("definition-into-java-source") {
    cleanWorkspace()
    val use = "app/src/main/kotlin/a/Use.kt"
    for {
      _ <- initialize(javaAndKotlinCallers)
      _ <- server.didOpen(use)
      greet <- definitionLines(use, "gr@@eet()")
    } yield assertEquals(
      greet,
      List("Greeter.java: public static String greet() { return \"hi\"; }"),
    )
  }

  // `Greeter.greet` is renamed in the Java buffer and never saved.
  private def unsavedJavaRename(openKotlinFirst: Boolean) = {
    cleanWorkspace()
    val use = "app/src/main/kotlin/a/Use.kt"
    def renameInJava() =
      server.didOpen(greeter).flatMap { _ =>
        server.didChange(greeter)(_.replace("greet()", "hello()"))
      }
    for {
      _ <- initialize(javaAndKotlinCallers)
      // A request loads the Kotlin compiler.
      _ <-
        if (openKotlinFirst)
          server.didOpen(use).flatMap(_ => definitionLines(use, "gr@@eet()"))
        else renameInJava()
      _ <- if (openKotlinFirst) renameInJava() else server.didOpen(use)
      _ <- server.didChange(use)(_.replace("greet()", "hello()"))
      hello <- definitionLines(use, "hel@@lo()")
    } yield assertEquals(
      hello,
      List("Greeter.java: public static String hello() { return \"hi\"; }"),
    )
  }

  test("unsaved-java-edit-reaches-loaded-kotlin-compiler") {
    unsavedJavaRename(openKotlinFirst = true)
  }

  test("unsaved-java-text-at-open-reaches-kotlin-compiler") {
    cleanWorkspace()
    val use = "app/src/main/kotlin/a/Use.kt"
    for {
      _ <- initialize(javaAndKotlinCallers)
      _ <- server.didOpen(use)
      // A request loads the Kotlin compiler.
      _ <- definitionLines(use, "gr@@eet()")
      // The editor opens Greeter.java with text that is not on disk.
      path = server.toPath(greeter)
      text = path.readText.replace("greet()", "hello()")
      _ <- server.fullServer
        .didOpen(
          new l.DidOpenTextDocumentParams(
            new l.TextDocumentItem(path.toURI.toString, "java", 1, text)
          )
        )
        .asScala
      _ <- server.didChange(use)(_.replace("greet()", "hello()"))
      hello <- definitionLines(use, "hel@@lo()")
    } yield assertEquals(
      hello,
      List("Greeter.java: public static String hello() { return \"hi\"; }"),
    )
  }

  test("unsaved-java-edit-reaches-new-kotlin-compiler") {
    unsavedJavaRename(openKotlinFirst = false)
  }

  for (strategy <- List("classpath", "sources"))
    test(s"definition-into-library-sources-$strategy") {
      definitionIntoLibrarySources(strategy)
    }

  private def definitionIntoLibrarySources(strategy: String) = {
    cleanWorkspace()
    val stdlib = tests.Library.fetchSources(
      "kotlin-stdlib",
      List(Dependency.of("org.jetbrains.kotlin", "kotlin-stdlib", "2.3.0")),
    )
    val jar = stdlib.classpath.entries.head
    val sources = stdlib.sources.entries.head
    val use = "app/src/main/kotlin/a/Use.kt"
    val useText =
      """|package a
         |
         |fun use() {
         |  println("x".uppercase())
         |  val xs = listOf(1)
         |  val r = Regex("a")
         |}
         |""".stripMargin
    def definition(query: String) = definitionLines(use, query)
    for {
      _ <- initialize(
        s"""|/.metals/mbt.json
            |{
            |  "dependencyModules": [ {
            |    "id": "org.jetbrains.kotlin:kotlin-stdlib:2.3.0",
            |    "jar": "${jar.toURI}",
            |    "sources": "${sources.toURI}"
            |  } ],
            |  "namespaces": { "app": {
            |    "sources": ["app/**"],
            |    "dependencyModules": ["org.jetbrains.kotlin:kotlin-stdlib:2.3.0"]
            |  } }
            |}
            |/$use
            |$useText""".stripMargin
      )
      _ = assertEquals(
        server.server.clientConfig.definitionIndexStrategy().value,
        strategy,
      )
      _ <- server.didOpen(use)
      println <- definition("printl@@n(")
      uppercase <- definition("upperca@@se()")
      listOf <- definition("listO@@f(")
      regex <- definition("Rege@@x(")
    } yield {
      assertEquals(
        println,
        List("Console.kt: public actual inline fun println(message: Any?) {"),
      )
      assertEquals(
        uppercase,
        List(
          "StringsJVM.kt: public actual inline fun String.uppercase(): String = (this as java.lang.String).toUpperCase(Locale.ROOT)"
        ),
      )
      assertEquals(
        listOf,
        List(
          "CollectionsJVM.kt: public actual fun <T> listOf(element: T): List<T> = java.util.Collections.singletonList(element)"
        ),
      )
      assertEquals(regex, List("Regex.kt: public actual class Regex"))
    }
  }
}
