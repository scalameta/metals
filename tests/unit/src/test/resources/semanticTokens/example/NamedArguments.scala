<<package>>/*keyword*/ <<example>>/*namespace*/

<<case>>/*keyword*/ <<class>>/*keyword*/ <<User>>/*class*/(
    <<name>>/*variable,declaration,readonly*/: <<String>>/*type*/ = {
      <<// assert default values have occurrences>>/*comment*/
      <<Map>>/*class*/.<<toString>>/*method*/
    }
)
<<object>>/*keyword*/ <<NamedArguments>>/*class*/ {
  <<final>>/*modifier*/ <<val>>/*keyword*/ <<susan>>/*variable,definition,readonly,static*/ = <<"Susan">>/*string*/
  <<val>>/*keyword*/ <<user1>>/*variable,definition,readonly,static*/ =
    <<User>>/*class*/
      .<<apply>>/*method,static*/(
        <<name>>/*parameter,readonly*/ = <<"John">>/*string*/
      )
  <<val>>/*keyword*/ <<user2>>/*variable,definition,readonly,static*/: <<User>>/*class*/ =
    <<User>>/*class*/(
      <<name>>/*parameter,readonly*/ = <<susan>>/*variable,readonly,static*/
    ).<<copy>>/*method*/(
      <<name>>/*parameter,readonly*/ = <<susan>>/*variable,readonly,static*/
    )

  <<// anonymous classes>>/*comment*/
  <<@>>/*keyword*/<<deprecated>>/*class*/(
    <<message>>/*parameter,readonly*/ = <<"a">>/*string*/,
    <<since>>/*parameter,readonly*/ = <<susan>>/*variable,readonly,static*/,
  ) <<def>>/*keyword*/ <<b>>/*method,definition,static,deprecated*/ = <<1>>/*number*/

  <<// vararg>>/*comment*/
  <<List>>/*class*/(
    <<elems>>/*parameter,readonly*/ = <<2>>/*number*/
  )

}