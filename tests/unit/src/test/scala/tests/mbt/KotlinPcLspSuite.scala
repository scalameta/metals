package tests.mbt

import scala.meta.internal.jdk.CollectionConverters.*
import scala.meta.internal.metals.config.UserConfiguration
import scala.meta.internal.metals.config.WorkspaceSymbolProviderConfig
import scala.meta.internal.metals.mbt.MbtBuildServer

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

  override def beforeEach(context: BeforeEach): Unit = {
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
}
