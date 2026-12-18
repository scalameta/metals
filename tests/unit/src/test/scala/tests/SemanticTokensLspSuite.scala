package tests

import scala.meta.internal.metals.{BuildInfo => V}

import munit.TestOptions

/**
 * Test for request "textDocument/semanticTokens/full"
 * https://microsoft.github.io/language-server-protocol/specifications/lsp/3.17/specification/#textDocument_semanticTokens
 */
class SemanticTokensLspSuite extends BaseLspSuite("SemanticTokens") {

  check(
    "empty-file",
    s"""|
        |""".stripMargin,
  )

  check(
    "comments",
    """|<<object>>/*keyword*/ <<Main>>/*class*/{
       |
       |   <</**>>/*comment*/
       |<<   * Test of Comment Block>>/*comment*/
       |<<   */>>/*comment*/  <<val>>/*keyword*/ <<x>>/*variable,definition,readonly*/ = <<1>>/*number*/
       |
       |  <<def>>/*keyword*/ <<add>>/*method,definition*/(<<a>>/*parameter,declaration,readonly*/ : <<Int>>/*class,abstract*/) = {
       |    <<// Single Line Comment>>/*comment*/
       |    <<a>>/*parameter,readonly*/ <<+>>/*method,abstract*/ <<1>>/*number*/ <<// com = 1>>/*comment*/
       |   }
       |}
       |""".stripMargin,
  )

  check(
    "enum-true-false",
    s"""|
        |<<package>>/*keyword*/ <<example>>/*namespace*/
        |<<import>>/*keyword*/ <<java>>/*namespace*/.<<nio>>/*namespace*/.<<file>>/*namespace*/.<<AccessMode>>/*enum*/
        |<<import>>/*keyword*/ <<java>>/*namespace*/.<<nio>>/*namespace*/.<<file>>/*namespace*/.<<AccessMode>>/*enum*/.<<READ>>/*enumMember*/
        |<<import>>/*keyword*/ <<java>>/*namespace*/.<<nio>>/*namespace*/.<<file>>/*namespace*/.<<AccessMode>>/*enum*/.<<WRITE>>/*enumMember*/
        |<<import>>/*keyword*/ <<java>>/*namespace*/.<<nio>>/*namespace*/.<<file>>/*namespace*/.<<AccessMode>>/*enum*/.<<EXECUTE>>/*enumMember*/
        |<<object>>/*keyword*/ <<Main>>/*class*/ {
        |  <<val>>/*keyword*/ <<vTrue>>/*variable,definition,readonly*/ = <<true>>/*keyword*/
        |  <<val>>/*keyword*/ <<vFalse>>/*variable,definition,readonly*/ = <<false>>/*keyword*/
        |  (<<null>>/*keyword*/: <<AccessMode>>/*enumMember*/) <<match>>/*keyword*/ {
        |    <<case>>/*keyword*/ <<READ>>/*enumMember*/ <<=>>>/*operator*/ <<0>>/*number*/
        |    <<case>>/*keyword*/ <<WRITE>>/*enumMember*/ <<=>>>/*operator*/
        |    <<case>>/*keyword*/ <<EXECUTE>>/*enumMember*/ <<=>>>/*operator*/
        |  }
        |}
        |""".stripMargin,
  )

  check(
    "multiline-comment",
    """| <</** This is >>/*comment*/
       |<<*  a multiline>>/*comment*/
       |<<*  comment>>/*comment*/
       |<<*/>>/*comment*/
       |
       |<<object>>/*keyword*/ <<A>>/*class*/ {}
       |""".stripMargin,
  )

  check(
    "multiline-comment-with-whitespace",
    """| <</** This is >>/*comment*/
       |<<*  a multiline>>/*comment*/
       |
       |<<*  comment>>/*comment*/
       |
       |<<*/>>/*comment*/
       |
       |<<object>>/*keyword*/ <<A>>/*class*/ {}
       |""".stripMargin,
  )

  check(
    "docstring",
    """|<<object>>/*keyword*/ <<A>>/*class*/ {
       |  <</**>>/*comment*/
       |<<    * Some example Scaladoc>>/*comment*/
       |<<    * >>/*comment*/<<@param>>/*keyword*/<< >>/*comment*/<<xs>>/*variable,readonly*/<< is [[>>/*comment*/<<scala.collection.immutable.List>>/*string*/<<]]>>/*comment*/
       |<<    * >>/*comment*/<<@throws>>/*keyword*/<< >>/*comment*/<<java.util.Exception>>/*class*/<< is [[>>/*comment*/<<scala.collection.immutable.List>>/*string*/<<]]>>/*comment*/
       |<<    * >>/*comment*/<<@return>>/*keyword*/<< the same list>>/*comment*/
       |<<    * >>/*comment*/<<@note>>/*keyword*/<< This is a note [[>>/*comment*/<<java.lang.String>>/*string*/<<]] or [[>>/*comment*/<<scala.collection.Seq>>/*string*/<<]]>>/*comment*/
       |<<    */>>/*comment*/
       |  <<def>>/*keyword*/ <<m>>/*method,definition*/(<<xs>>/*parameter,declaration,readonly*/: <<List>>/*type*/[<<Int>>/*class,abstract*/]): <<List>>/*type*/[<<Int>>/*class,abstract*/] = <<xs>>/*parameter,readonly*/
       |}
       |""".stripMargin,
  )

  check(
    "using-directive",
    """|<<//>>>/*comment*/ <<using>>/*keyword*/ <<lib>>/*variable,readonly*/ <<"abc::abc:123">>/*string*/
       |<<//>>>/*comment*/ <<using>>/*keyword*/ <<scala>>/*variable,readonly*/ <<"3.1.1">>/*string*/
       |<<//>>>/*comment*/ <<using>>/*keyword*/ <<options>>/*variable,readonly*/ <<"-Xasync">>/*string*/, <<"-Xfatal-warnings">>/*string*/
       |<<//>>>/*comment*/ <<using>>/*keyword*/ <<packaging.provided>>/*variable,readonly*/ <<"org.apache.spark::spark-sql">>/*string*/
       |<<//>>>/*comment*/ <<using>>/*keyword*/ <<target.platform>>/*variable,readonly*/ <<"scala-js">>/*string*/, <<"scala-native">>/*string*/
       |<<//>>>/*comment*/ <<using>>/*keyword*/ <<lib>>/*variable,readonly*/ <<"io.circe::circe-core:0.14.0">>/*string*/, <<"io.circe::circe-core_native::0.14.0">>/*string*/
       |<<object>>/*keyword*/ <<A>>/*class*/ {}
       |""".stripMargin,
  )

  check(
    "using-directives-no-quotes",
    """|<<//>>>/*comment*/ <<using>>/*keyword*/ <<lib>>/*variable,readonly*/ <<abc::abc:123>>/*string*/
       |<<//>>>/*comment*/ <<using>>/*keyword*/ <<scala>>/*variable,readonly*/ <<3.1.1>>/*string*/
       |<<//>>>/*comment*/ <<using>>/*keyword*/ <<options>>/*variable,readonly*/ <<-Xasync>>/*string*/, <<-Xfatal-warnings>>/*string*/
       |<<//>>>/*comment*/ <<using>>/*keyword*/ <<packaging.provided>>/*variable,readonly*/ <<org.apache.spark::spark-sql>>/*string*/
       |<<//>>>/*comment*/ <<using>>/*keyword*/ <<target.platform>>/*variable,readonly*/ <<scala-js>>/*string*/, <<scala-native>>/*string*/
       |<<//>>>/*comment*/ <<using>>/*keyword*/ <<lib>>/*variable,readonly*/ <<io.circe::circe-core:0.14.0>>/*string*/, <<io.circe::circe-core_native::0.14.0>>/*string*/
       |<<object>>/*keyword*/ <<A>>/*class*/ {}
       |""".stripMargin,
  )

  check(
    "simple",
    """|<<package>>/*keyword*/ <<a>>/*namespace*/
       |
       |<<object>>/*keyword*/ <<A>>/*class*/ {
       |  <<case>>/*keyword*/ <<class>>/*keyword*/ <<B>>/*class*/(<<c>>/*variable,declaration,readonly*/: <<Int>>/*class,abstract*/)
       |}
       |""".stripMargin,
  )

  check(
    "predef",
    """|<<object>>/*keyword*/ <<Main>>/*class*/ {
       |  <<val>>/*keyword*/ <<x>>/*variable,definition,readonly*/ = <<List>>/*class*/(<<1>>/*number*/,<<2>>/*number*/,<<3>>/*number*/)
       |  <<val>>/*keyword*/ <<y>>/*variable,definition,readonly*/ = a <<match>>/*keyword*/ {
       |    <<case>>/*keyword*/ <<List>>/*class*/(a,b,c) <<=>>>/*operator*/ a
       |    <<case>>/*keyword*/ <<_>>/*variable,readonly*/ <<=>>>/*operator*/ <<0>>/*number*/
       |  }
       |  <<val>>/*keyword*/ <<z>>/*variable,definition,readonly*/ = <<Set>>/*class*/(<<1>>/*number*/,<<2>>/*number*/,<<3>>/*number*/)
       |  <<val>>/*keyword*/ <<w>>/*variable,definition,readonly*/ = <<Right>>/*class*/(<<1>>/*number*/)
       |}
       |""".stripMargin,
  )

  check(
    "case-class",
    """|<<case>>/*keyword*/ <<class>>/*keyword*/ <<Foo>>/*class*/(<<i>>/*variable,declaration,readonly*/: <<Int>>/*class,abstract*/, <<j>>/*variable,declaration,readonly*/: <<Int>>/*class,abstract*/)
       |
       |
       |<<object>>/*keyword*/ <<A>>/*class*/ {
       |  <<val>>/*keyword*/ <<f>>/*variable,definition,readonly*/ = <<Foo>>/*class*/(<<1>>/*number*/,<<2>>/*number*/)
       |}
       |""".stripMargin,
  )

  check(
    "mutable",
    """|<<package>>/*keyword*/ <<a>>/*namespace*/
       |
       |<<object>>/*keyword*/ <<A>>/*class*/ {
       |  <<var>>/*keyword*/ <<abc>>/*variable,definition*/ = <<123>>/*number*/
       |  <<var>>/*keyword*/ <<edf>>/*variable,definition*/ = <<abc>>/*variable*/ <<+>>/*method,abstract*/ <<2>>/*number*/
       |  <<abc>>/*variable*/ = <<edf>>/*variable*/ <<->>/*method,abstract*/ <<2>>/*number*/
       |  <<A>>/*class*/.<<edf>>/*variable*/ = <<A>>/*class*/.<<abc>>/*variable*/ 
       |
       |  <<def>>/*keyword*/ <<m>>/*method,definition*/() = {
       |    <<var>>/*keyword*/ <<beta>>/*variable,definition*/ = <<3>>/*number*/
       |    <<beta>>/*variable*/ = <<beta>>/*variable*/ <<+>>/*method,abstract*/ <<1>>/*number*/
       |    <<beta>>/*variable*/
       |  }
       |}
       |""".stripMargin,
  )

  check(
    "self-type",
    """|<<package>>/*keyword*/ <<a>>/*namespace*/
       |
       |<<object>>/*keyword*/ <<Abc>>/*class*/ { self: Any <<=>>>/*operator*/
       |  <<val>>/*keyword*/ <<xyz>>/*variable,definition,readonly*/ = <<1>>/*number*/
       |}
       |""".stripMargin,
  )

  check(
    "self-type2",
    """|<<package>>/*keyword*/ <<a>>/*namespace*/
       |
       |<<import>>/*keyword*/ <<scala>>/*namespace*/.<<util>>/*namespace*/.<<chaining>>/*class*/.<<_>>/*variable,readonly*/
       |
       |
       |<<trait>>/*keyword*/ <<User>>/*interface,abstract*/ {
       |  <<def>>/*keyword*/ <<username>>/*method,declaration,abstract*/: <<String>>/*type*/
       |}
       |
       |<<trait>>/*keyword*/ <<Tweeter>>/*interface,abstract*/ {
       |  self: <<User>>/*interface,abstract*/ <<=>>>/*operator*/  <<// reassign this>>/*comment*/
       |  <<def>>/*keyword*/ <<tweet>>/*method,definition*/(<<tweetText>>/*parameter,declaration,readonly*/: <<String>>/*type*/) = <<println>>/*method*/(<<s>>/*keyword*/<<">>/*string*/<<$>>/*keyword*/<<username>>/*method,abstract*/<<: >>/*string*/<<$>>/*keyword*/<<tweetText>>/*parameter,readonly*/<<">>/*string*/)
       |}
       |""".stripMargin,
  )

  check(
    "wildcard-import",
    """|<<package>>/*keyword*/ <<a>>/*namespace*/
       |
       |<<import>>/*keyword*/ <<scala>>/*namespace*/.<<util>>/*namespace*/.<<chaining>>/*class*/.<<_>>/*variable,readonly*/
       |
       |<<object>>/*keyword*/ <<A>>/*class*/ {}
       |""".stripMargin,
  )

  check(
    "import-selector",
    """|<<package>>/*keyword*/ <<a>>/*namespace*/
       |
       |<<import>>/*keyword*/ <<a>>/*namespace*/.<<Tag>>/*class*/.<<@@>>/*type*/
       |
       |<<object>>/*keyword*/ <<A>>/*class*/ {
       |  <<case>>/*keyword*/ <<class>>/*keyword*/ <<B>>/*class*/(<<c>>/*variable,declaration,readonly*/: <<Int>>/*class,abstract*/)
       |}
       |
       |<<object>>/*keyword*/ <<Tag>>/*class*/ {
       |  <<type>>/*keyword*/ <<@@>>/*type,definition*/ = <<Int>>/*class,abstract*/
       |}""".stripMargin,
  )

  check(
    "interpolated-string",
    s"""|<<package>>/*keyword*/ <<a>>/*namespace*/
        |<<object>>/*keyword*/ <<A>>/*class*/ {
        |<<s>>/*keyword*/<<\"\"\">>/*string*/
        |<<some text>>/*string*/
        |<<\"\"\">>/*string*/
        |}
        |""".stripMargin,
  )

  // https://github.com/scalameta/metals/issues/8887
  private val multilineInterpolatorAtColumnZero =
    s"""|<<object>>/*keyword*/ <<Repro>>/*class*/ {
        |  <<val>>/*keyword*/ <<name>>/*variable,definition,readonly*/: <<String>>/*type*/ = <<"world">>/*string*/
        |  <<val>>/*keyword*/ <<message>>/*variable,definition,readonly*/ =
        |    <<s>>/*keyword*/<<\"\"\">>/*string*/<<Intro line.>>/*string*/
        |<<$$>>/*keyword*/<<name>>/*variable,readonly*/
        |
        |<<Outro.>>/*string*/<<$$>>/*keyword*/<<name>>/*variable,readonly*/
        |
        |<<$$>>/*keyword*/<<name>>/*variable,readonly*/<<\"\"\">>/*string*/
        |  <<val>>/*keyword*/ <<afterString>>/*variable,definition,readonly*/ = <<42>>/*number*/
        |}
        |""".stripMargin

  check(
    "multiline-interpolator-at-column-zero",
    multilineInterpolatorAtColumnZero,
  )

  check(
    "multiline-interpolator-at-column-zero-scala3",
    multilineInterpolatorAtColumnZero,
    scalaVersion = Some("3.3.8"),
  )

  check(
    "interpolated-string2",
    s"""|<<package>>/*keyword*/ <<a>>/*namespace*/
        |<<object>>/*keyword*/ <<A>>/*class*/ {
        |<<s>>/*keyword*/<<\"\"\">>/*string*/
        |<<some text>>/*string*/
        |<< >>/*string*/<<\"\"\">>/*string*/
        |}
        |""".stripMargin,
  )

  check(
    "escapes",
    s"""|<<object>>/*keyword*/ <<O>>/*class*/ {
        |  <<val>>/*keyword*/ <<stringEscape>>/*variable,definition,readonly*/ = <<"smth >>/*string*/<<\\n>>/*regexp*/<<\\">>/*regexp*/<< rest>>/*string*/<<\\n>>/*regexp*/<<">>/*string*/
        |  <<val>>/*keyword*/ <<multilineString>>/*variable,definition,readonly*/ = <<\"\"\"\\n\"\"\">>/*string*/
        |  <<val>>/*keyword*/ <<charEscape>>/*variable,definition,readonly*/ = <<'>>/*string*/<<\\n>>/*regexp*/<<'>>/*string*/
        |  <<val>>/*keyword*/ <<interpolatorEscape>>/*variable,definition,readonly*/ = <<s>>/*keyword*/<<">>/*string*/<<$$$$>>/*regexp*/<<smth >>/*string*/<<\\n>>/*regexp*/<<\\">>/*regexp*/<< rest>>/*string*/<<">>/*string*/
        |  <<val>>/*keyword*/ <<unicode>>/*variable,definition,readonly*/ = <<s>>/*keyword*/<<\"\"\">>/*string*/<<\\u202c>>/*regexp*/<<\"\"\">>/*string*/
        |}
        |""".stripMargin,
  )

  check(
    "doobie-sql-select",
    s"""|<<import>>/*keyword*/ <<doobie>>/*namespace*/.<<implicits>>/*class*/.<<_>>/*variable,readonly*/
        |
        |<<object>>/*keyword*/ <<SQL>>/*class*/ {
        |  <<val>>/*keyword*/ <<query>>/*variable,definition,readonly*/ = <<sql>>/*keyword*/<<\"\"\">>/*string*/<<SELECT>>/*keyword*/ <<name>>/*variable*/, <<age>>/*variable*/ <<FROM>>/*keyword*/ <<users>>/*variable*/ <<WHERE>>/*keyword*/ <<age>>/*variable*/ <<>>>/*operator*/ <<30>>/*number*/<<\"\"\">>/*string*/
        |}
        |""".stripMargin,
    libraryDependencies = List("org.tpolecat::doobie-core:1.0.0-RC2"),
  )

  check(
    "doobie-fragment-composition",
    s"""|<<import>>/*keyword*/ <<doobie>>/*namespace*/.<<implicits>>/*class*/.<<_>>/*variable,readonly*/
        |
        |<<object>>/*keyword*/ <<SQL>>/*class*/ {
        |  <<val>>/*keyword*/ <<baseQuery>>/*variable,definition,readonly*/ = <<fr>>/*keyword*/<<\"\"\">>/*string*/<<SELECT>>/*keyword*/ <<name>>/*variable*/, <<age>>/*variable*/ <<FROM>>/*keyword*/ <<users>>/*variable*/<<\"\"\">>/*string*/
        |  <<val>>/*keyword*/ <<condition>>/*variable,definition,readonly*/ = <<fr>>/*keyword*/<<\"\"\">>/*string*/<<WHERE>>/*keyword*/ <<age>>/*variable*/ <<>>>/*operator*/ <<30>>/*number*/<<\"\"\">>/*string*/
        |  <<val>>/*keyword*/ <<query>>/*variable,definition,readonly*/ = <<baseQuery>>/*variable,readonly*/ <<++>>/*method*/ <<condition>>/*variable,readonly*/
        |}
        |""".stripMargin,
    libraryDependencies = List("org.tpolecat::doobie-core:1.0.0-RC2"),
  )

  check(
    "doobie-sql-with-variable-literal",
    s"""|<<import>>/*keyword*/ <<doobie>>/*namespace*/.<<implicits>>/*class*/.<<_>>/*variable,readonly*/
        |
        |<<object>>/*keyword*/ <<SQL>>/*class*/ {
        |  <<val>>/*keyword*/ <<username>>/*variable,definition,readonly*/ = <<"John">>/*string*/
        |  <<val>>/*keyword*/ <<query>>/*variable,definition,readonly*/ = <<sql>>/*keyword*/<<\"\"\">>/*string*/<<SELECT>>/*keyword*/ <<*>>/*operator*/ <<FROM>>/*keyword*/ <<users>>/*variable*/ <<WHERE>>/*keyword*/ <<name>>/*variable*/ <<=>>/*operator*/ <<'prefix->>/*string*/<<$$>>/*keyword*/<<username>>/*variable,readonly*/<<-suffix'>>/*string*/<<\"\"\">>/*string*/
        |}
        |""".stripMargin,
    libraryDependencies = List("org.tpolecat::doobie-core:1.0.0-RC2"),
  )

  check(
    "doobie-postgresql-cast-operators",
    s"""|<<import>>/*keyword*/ <<doobie>>/*namespace*/.<<implicits>>/*class*/.<<_>>/*variable,readonly*/
        |
        |<<object>>/*keyword*/ <<SQL>>/*class*/ {
        |  <<val>>/*keyword*/ <<query>>/*variable,definition,readonly*/ = <<fr>>/*keyword*/<<\"\"\">>/*string*/<<SELECT>>/*keyword*/
        |    <<jsonb_path_query>>/*function*/(<<entry>>/*variable*/, <<'dateRange'>>/*string*/)<<::>>/*operator*/<<TEXT>>/*keyword*/<<::>>/*operator*/<<DATE>>/*keyword*/ <<as>>/*keyword*/ <<from_date>>/*variable*/
        |    <<FROM>>/*keyword*/ <<subq0>>/*variable*/<<\"\"\">>/*string*/
        |}
        |""".stripMargin,
    libraryDependencies = List("org.tpolecat::doobie-core:1.0.0-RC2"),
  )

  check(
    "doobie-sql-with-dollar-escape",
    s"""|<<import>>/*keyword*/ <<doobie>>/*namespace*/.<<implicits>>/*class*/.<<_>>/*variable,readonly*/
        |
        |<<object>>/*keyword*/ <<SQL>>/*class*/ {
        |  <<val>>/*keyword*/ <<query>>/*variable,definition,readonly*/ = <<fr>>/*keyword*/<<\">>/*string*/<<SELECT>>/*keyword*/ <<'$$$$.path'>>/*string*/<<::>>/*operator*/<<TEXT>>/*keyword*/ <<FROM>>/*keyword*/ <<t>>/*variable*/<<\">>/*string*/
        |}
        |""".stripMargin,
    libraryDependencies = List("org.tpolecat::doobie-core:1.0.0-RC2"),
  )

  check(
    "doobie-nested-sql-interpolator",
    s"""|<<import>>/*keyword*/ <<doobie>>/*namespace*/.<<implicits>>/*class*/.<<_>>/*variable,readonly*/
        |
        |<<object>>/*keyword*/ <<NestedSqlInterpolator>>/*class*/ {
        |  <<val>>/*keyword*/ <<query>>/*variable,definition,readonly*/ = 
        |    <<fr>>/*keyword*/<<\"\"\">>/*string*/<<SELECT>>/*keyword*/ <<*>>/*operator*/ <<FROM>>/*keyword*/ <<t>>/*variable*/ <<WHERE>>/*keyword*/ 
        |         (<<$$>>/*keyword*/{<<fr>>/*keyword*/<<\">>/*string*/<<age>>/*variable*/ <<=>>/*operator*/ <<20>>/*number*/<<\">>/*string*/})
        |         <<IS>>/*keyword*/ <<TRUE>>/*keyword*/
        |<<\"\"\">>/*string*/
        |}
        |""".stripMargin,
    libraryDependencies = List("org.tpolecat::doobie-core:1.0.0-RC2"),
  )

  check(
    "doobie-sql-with-scala-interpolator",
    s"""|<<import>>/*keyword*/ <<doobie>>/*namespace*/.<<implicits>>/*class*/.<<_>>/*variable,readonly*/
        |
        |<<object>>/*keyword*/ <<NestedSqlInterpolator>>/*class*/ {
        |  <<val>>/*keyword*/ <<query>>/*variable,definition,readonly*/ = 
        |    <<fr>>/*keyword*/<<\"\"\">>/*string*/<<SELECT>>/*keyword*/ <<*>>/*operator*/ <<FROM>>/*keyword*/ <<t>>/*variable*/ <<WHERE>>/*keyword*/ 
        |         (<<$$>>/*keyword*/{<<s>>/*keyword*/<<\">>/*string*/<<age = 20>>/*string*/<<\">>/*string*/})
        |         <<IS>>/*keyword*/ <<TRUE>>/*keyword*/
        |<<\"\"\">>/*string*/
        |}
        |""".stripMargin,
    libraryDependencies = List("org.tpolecat::doobie-core:1.0.0-RC2"),
  )

  check(
    "doobie-sql-comments",
    s"""|<<import>>/*keyword*/ <<doobie>>/*namespace*/.<<implicits>>/*class*/.<<_>>/*variable,readonly*/
        |
        |<<object>>/*keyword*/ <<SQL>>/*class*/ {
        |  <<val>>/*keyword*/ <<query>>/*variable,definition,readonly*/ = <<fr>>/*keyword*/<<\"\"\">>/*string*/<<-- Users older than 30, as 'a' group by age>>/*comment*/
        |    <<SELECT>>/*keyword*/ <</* all the columns */>>/*comment*/ <<*>>/*operator*/ <<FROM>>/*keyword*/ <<users>>/*variable*/ <<-- the table>>/*comment*/
        |    <<WHERE>>/*keyword*/ <<age>>/*variable*/ <<>>>/*operator*/ <<30>>/*number*/<<\"\"\">>/*string*/
        |}
        |""".stripMargin,
    libraryDependencies = List("org.tpolecat::doobie-core:1.0.0-RC2"),
  )

  check(
    "doobie-sql-comment-with-splice",
    s"""|<<import>>/*keyword*/ <<doobie>>/*namespace*/.<<implicits>>/*class*/.<<_>>/*variable,readonly*/
        |
        |<<object>>/*keyword*/ <<SQL>>/*class*/ {
        |  <<val>>/*keyword*/ <<age>>/*variable,definition,readonly*/ = <<30>>/*number*/
        |  <<val>>/*keyword*/ <<query>>/*variable,definition,readonly*/ = <<fr>>/*keyword*/<<\"\"\">>/*string*/<<SELECT>>/*keyword*/ <<*>>/*operator*/ <<FROM>>/*keyword*/ <<users>>/*variable*/ <<-- older than >>/*comment*/<<$$>>/*keyword*/<<age>>/*variable,readonly*/<< and more>>/*comment*/
        |    <<WHERE>>/*keyword*/ <<age>>/*variable*/ <<>>>/*operator*/ <<$$>>/*keyword*/<<age>>/*variable,readonly*/<<\"\"\">>/*string*/
        |}
        |""".stripMargin,
    libraryDependencies = List("org.tpolecat::doobie-core:1.0.0-RC2"),
  )

  check(
    "doobie-sql-multiline-block-comment",
    s"""|<<import>>/*keyword*/ <<doobie>>/*namespace*/.<<implicits>>/*class*/.<<_>>/*variable,readonly*/
        |
        |<<object>>/*keyword*/ <<SQL>>/*class*/ {
        |  <<val>>/*keyword*/ <<query>>/*variable,definition,readonly*/ = <<fr>>/*keyword*/<<\"\"\">>/*string*/<</* select all>>/*comment*/
        |<<    from users */>>/*comment*/ <<SELECT>>/*keyword*/ <<*>>/*operator*/ <<FROM>>/*keyword*/ <<users>>/*variable*/<<\"\"\">>/*string*/
        |}
        |""".stripMargin,
    libraryDependencies = List("org.tpolecat::doobie-core:1.0.0-RC2"),
  )

  check(
    "doobie-sql-parameters-and-quoted-identifiers",
    s"""|<<import>>/*keyword*/ <<doobie>>/*namespace*/.<<implicits>>/*class*/.<<_>>/*variable,readonly*/
        |
        |<<object>>/*keyword*/ <<SQL>>/*class*/ {
        |  <<val>>/*keyword*/ <<table>>/*variable,definition,readonly*/ = <<"events">>/*string*/
        |  <<val>>/*keyword*/ <<query>>/*variable,definition,readonly*/ = <<sql>>/*keyword*/<<\"\"\">>/*string*/<<SELECT>>/*keyword*/ <<*>>/*operator*/ <<FROM>>/*keyword*/ <<`project.>>/*variable*/<<$$>>/*keyword*/<<table>>/*variable,readonly*/<<`>>/*variable*/
        |    <<WHERE>>/*keyword*/ <<id>>/*variable*/ <<IN>>/*keyword*/ <<UNNEST>>/*function*/(<<@ids>>/*variable,readonly*/)<<\"\"\">>/*string*/
        |}
        |""".stripMargin,
    libraryDependencies = List("org.tpolecat::doobie-core:1.0.0-RC2"),
  )

  check(
    "doobie-sql-operator-after-an-empty-part",
    s"""|<<import>>/*keyword*/ <<doobie>>/*namespace*/.<<implicits>>/*class*/.<<_>>/*variable,readonly*/
        |
        |<<object>>/*keyword*/ <<SQL>>/*class*/ {
        |  <<val>>/*keyword*/ <<a>>/*variable,definition,readonly*/ = <<1>>/*number*/
        |  <<val>>/*keyword*/ <<query>>/*variable,definition,readonly*/ = <<sql>>/*keyword*/<<\"\"\">>/*string*/<<SELECT>>/*keyword*/ <<$$>>/*keyword*/<<a>>/*variable,readonly*/<<$$>>/*keyword*/<<a>>/*variable,readonly*/<<|>>/*operator*/ <<2>>/*number*/<<\"\"\">>/*string*/
        |}
        |""".stripMargin,
    libraryDependencies = List("org.tpolecat::doobie-core:1.0.0-RC2"),
  )

  check(
    "into-soft-keyword",
    """|<<import>>/*keyword*/ <<scala>>/*namespace*/.<<language>>/*class*/.<<experimental>>/*class*/.<<into>>/*class,deprecated*/
       |
       |<<into>>/*keyword*/ <<trait>>/*keyword*/ <<Modifier>>/*interface,abstract*/
       |
       |<<given>>/*keyword*/ <<Conversion>>/*class,abstract*/[<<String>>/*type*/, <<Modifier>>/*interface,abstract*/] = <<_>>/*variable,readonly*/ <<match>>/*keyword*/ { <<case>>/*keyword*/ <<_>>/*variable,readonly*/ <<=>>>/*operator*/ <<new>>/*keyword*/ <<Modifier>>/*interface,abstract*/ {} }
       |
       |<<def>>/*keyword*/ <<process>>/*method,definition*/(<<m>>/*parameter,declaration,readonly*/: <<Modifier>>/*interface,abstract*/): <<Unit>>/*class,abstract*/ = ()
       |
       |<<val>>/*keyword*/ <<_>>/*variable,readonly*/ = <<process>>/*method*/(<<"test">>/*string*/)
       |""".stripMargin,
    scalaVersion = Some(V.scalaLTS39),
  )

  test("new-changes") {
    val expected =
      """|<<package>>/*keyword*/ <<a>>/*namespace*/
         |<<object>>/*keyword*/ <<Main>>/*class*/ {
         |  <<def>>/*keyword*/ <<a>>/*method,definition*/: <<String>>/*type*/ = {
         |    <<val>>/*keyword*/ <<b>>/*variable,definition,readonly*/ = <<3>>/*number*/
         |    <<b>>/*variable,readonly*/ <<+>>/*method,deprecated,abstract*/ <<4>>/*number*/
         |""".stripMargin
    val fileContent = expected.replaceAll(raw"<<|>>|/\*.*?\*/", "")
    for {
      _ <- initialize(
        s"""/metals.json
           |{"a":{}}
           |/a/src/main/scala/a/Main.scala
           |
           |/a/src/main/scala/a/OtherFile.scala
           |package a
           |object A
           |""".stripMargin,
        expectError = true,
      )
      _ <- server.didChangeConfiguration(
        """{
          |  "enable-semantic-highlighting": true
          |}
          |""".stripMargin
      )
      _ <- server.didOpen("a/src/main/scala/a/Main.scala")
      _ <- server.didChange("a/src/main/scala/a/Main.scala")(_ => fileContent)
      _ <- server.didSave("a/src/main/scala/a/Main.scala")
      _ <- server.didOpen("a/src/main/scala/a/OtherFile.scala")
      // triggers outline compile on `Main.scala`
      _ <- server.assertSemanticHighlight(
        "a/src/main/scala/a/OtherFile.scala",
        """|<<package>>/*keyword*/ <<a>>/*namespace*/
           |<<object>>/*keyword*/ <<A>>/*class*/
           |""".stripMargin,
        """|package a
           |object A
           |""".stripMargin,
      )
      _ <- server.didOpen("a/src/main/scala/a/Main.scala")
      // tests if we do full compile after outline compile
      _ <- server.assertSemanticHighlight(
        "a/src/main/scala/a/Main.scala",
        expected,
        fileContent,
      )
    } yield ()
  }

  def check(
      name: TestOptions,
      expected: String,
      fileName: String = "Main.scala",
      libraryDependencies: List[String] = Nil,
      scalaVersion: Option[String] = None,
  )(implicit loc: munit.Location): Unit = {
    val fileContent =
      TestSemanticTokens.removeSemanticHighlightDecorations(expected)

    val filePath = "a/src/main/scala/a/" + fileName
    val absFilePath = "/" + filePath
    val scalaVersionJson =
      scalaVersion.map(v => s""""scalaVersion": "$v",""").getOrElse("")

    test(name) {
      for {
        // potentially we could derive input from
        _ <- initialize(
          s"""/metals.json
             |{
             |  "a": {
             |    $scalaVersionJson
             |    "libraryDependencies": ${libraryDependencies.map("\"" + _ + "\"").mkString("[", ",", "]")}
             |  }
             |}
             |${absFilePath.trim()}
             |${fileContent}
             |""".stripMargin,
          expectError = true,
        )
        _ <- server.didChangeConfiguration(
          """{
            |  "enable-semantic-highlighting": true
            |}
            |""".stripMargin
        )
        _ <- server.didOpen(filePath)
        _ <- server.assertSemanticHighlight(
          filePath,
          expected,
          fileContent,
        )
      } yield ()
    }
  }

}
