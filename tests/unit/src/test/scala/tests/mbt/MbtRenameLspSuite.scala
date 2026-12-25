package tests.mbt

import scala.concurrent.Future

import scala.meta.internal.metals.InitializationOptions
import scala.meta.internal.metals.config.AutoImportBuildKind
import scala.meta.internal.metals.config.ReferenceProviderConfig
import scala.meta.internal.metals.config.UserConfiguration
import scala.meta.internal.metals.config.WorkspaceSymbolProviderConfig
import scala.meta.internal.metals.mbt.MbtBuildServer

import tests.BaseRenameLspSuite
import tests.BuildInfo
import tests.TestRanges
import tests.TestingServer

class MbtRenameLspSuite extends BaseRenameLspSuite("mbt-rename") {

  override protected def initializationOptions: Option[InitializationOptions] =
    Some(TestingServer.TestDefault)

  override def initializeGitRepo: Boolean = true

  override def userConfig: UserConfiguration =
    super.userConfig.copy(
      fallbackScalaVersion = Some(BuildInfo.scalaVersion),
      workspaceSymbolProvider = WorkspaceSymbolProviderConfig.MBT,
      referenceProvider = ReferenceProviderConfig.MBT,
      preferredBuildServer = Some(MbtBuildServer.name),
      autoImportBuilds = AutoImportBuildKind.All,
    )

  override def useMbt: Boolean = true
  override def defaultMbtJson: String =
    """|{
       |  "namespaces" : {
       |    "a" : {
       |      "sources": ["a/src/main/java/**", "a/src/main/scala/**"]
       |    }
       |  }
       |}""".stripMargin

  List("owner", "caller").foreach { firstSave =>
    test(s"java-unsaved-references-save-$firstSave-first") {
      cleanWorkspace()
      val owner = "a/src/main/java/a/Owner.java"
      val caller = "a/src/main/java/a/Caller.java"
      val added = "a/src/main/java/a/Added.java"
      val declaration =
        "package a; public class Owner { public int original() { return 1; } }"
      val call =
        "package a; class Caller { int run(Owner obj) { return obj.original(); } }"
      val empty = "package a; class Added { int run(Owner obj) { return 0; } }"
      val single = empty.replace("return 0", "return obj.original()")
      val double = call.replace("return obj", "return obj.original() + obj")

      def checkUsages(
          name: String,
          sources: Map[String, String],
          expected: Set[String],
          from: String = owner,
          renameExpected: Option[Set[String]] = None,
      ) = {
        val query = sources(from).replace(name, s"@@$name")
        val newName = if (name == "original") "renamed" else "finalName"

        for {
          locations <- server.getReferenceLocations(from, query)
          edits <- server.renameToEdit(from, query, newName)
        } yield {
          val references =
            TestRanges.renderLocationsAsString(sources, locations)
          sources.map { (file, code) =>
            val marked =
              if (expected(file)) code.replace(name, s"<<$name>>") else code
            assertEquals(references(file), marked)
            val result =
              TestRanges.renderEditAsString(file, code, edits).getOrElse(code)
            val edited =
              if (renameExpected.getOrElse(expected)(file))
                code.replace(name, newName)
              else code
            assertEquals(result, edited)
            file -> result
          }
        }
      }

      val initial = Map(owner -> declaration, caller -> call, added -> empty)
      val changed = initial ++ Map(caller -> double, added -> single)
      val existing = Set(owner, caller)
      for {
        _ <- initialize(
          s"""|/.metals/mbt.json
              |$defaultMbtJson
              |/$owner
              |$declaration
              |/$caller
              |$call
              |/$added
              |$empty
              |""".stripMargin
        )
        _ <- Future.sequence(initial.keys.map(server.didOpen(_)))
        _ <- server.didChange(caller)(_ => double)
        _ <- server.didChange(added)(_ => single)
        _ <- checkUsages("original", changed, existing)
        _ <- server.didChange(added)(_ => empty)
        _ <- server.didChange(caller)(_ => call)
        _ <- checkUsages("original", initial, existing)
        _ <- server.didChange(added)(_ => single)
        _ <- server.didClose(added)
        renamed <- checkUsages("original", initial, existing)
        _ <- server.didChange(owner)(_ => renamed(owner))
        _ <- server.didChange(caller)(_ => renamed(caller))
        _ <- checkUsages("renamed", renamed, Set(owner))
        _ <- checkUsages(
          "renamed",
          renamed,
          Set(caller),
          caller,
          Some(Set.empty),
        )
        _ <- server.didSave(if (firstSave == "owner") owner else caller)
        _ <- checkUsages("renamed", renamed, Set(owner))
        _ <- server.didSave(if (firstSave == "owner") caller else owner)
        _ <- checkUsages("renamed", renamed, Set(owner))
        _ <- checkUsages(
          "renamed",
          renamed,
          Set(caller),
          caller,
          Some(Set(owner)),
        )
        removed = renamed.updated(
          caller,
          renamed(caller).replace("obj.renamed()", "0"),
        )
        _ <- server.didChange(caller)(_ => removed(caller))
        _ <- checkUsages("renamed", removed, Set(owner))
        _ <- server.didClose(caller)
        restored <- server.getReferenceLocations(
          owner,
          renamed(owner).replace("renamed", "@@renamed"),
        )
      } yield {
        val references = TestRanges.renderLocationsAsString(renamed, restored)
        assertEquals(
          references(caller),
          renamed(caller).replace("renamed", "<<renamed>>"),
        )
      }
    }
  }

  renamed(
    "basic",
    """|/a/src/main/scala/a/Main.scala
       |package a
       |object Main{
       |  val <<toRename>> = 123
       |}
       |/a/src/main/scala/a/Main2.scala
       |package a
       |object Main2{
       |  val toRename = Main.<<toR@@ename>>
       |}
       |""".stripMargin,
    newName = "otherRename",
  )

  renamed(
    "java",
    """|/a/src/main/java/a/Other.java
       |package a;
       |public class <<Other>>{
       |
       |  <<Other>> other;
       |  public <<Other>>(){
       |
       |  }
       |}
       |/a/src/main/java/a/Main.java
       |package a;
       |public class Main{
       |  <<Other>> other = new <<Oth@@er>>();
       |}
       |""".stripMargin,
    newName = "Renamed",
    fileRenames =
      Map("a/src/main/java/a/Other.java" -> "a/src/main/java/a/Renamed.java"),
  )

  renamed(
    "java-constructor",
    """|/a/src/main/java/a/Other.java
       |package a;
       |public class <<Other>>{
       |
       |  <<Other>> other;
       |  public <<Other>>(){
       |    this(42);
       |  }
       |  public <<Other>>(int x){
       |    this.x = x;
       |  }
       |
       |  public <<Other>>(int x, String type)
       |  {
       |    this();
       |  }
       |
       |  private int x;
       |}
       |/a/src/main/java/a/Main.java
       |package a;
       |public class Main{
       |  <<Other>> other = new <<Oth@@er>>();
       |}
       |""".stripMargin,
    newName = "Renamed",
    fileRenames =
      Map("a/src/main/java/a/Other.java" -> "a/src/main/java/a/Renamed.java"),
  )

}
