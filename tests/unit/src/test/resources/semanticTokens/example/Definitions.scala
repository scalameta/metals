<<package>>/*keyword*/ <<example>>/*namespace*/

<<import>>/*keyword*/ <<io>>/*namespace*/.<<circe>>/*namespace*/.<<derivation>>/*namespace*/.<<deriveDecoder>>/*variable,readonly*/
<<import>>/*keyword*/ <<io>>/*namespace*/.<<circe>>/*namespace*/.<<derivation>>/*namespace*/.<<deriveEncoder>>/*variable,readonly*/

<<class>>/*keyword*/ <<Definitions>>/*class*/ {
  <<Predef>>/*class*/.<<any2stringadd>>/*method,static,deprecated*/(<<1>>/*number*/)
  <<List>>/*class*/[
    <<java>>/*namespace*/.<<util>>/*namespace*/.<<Map>>/*class*/.<<Entry>>/*interface,abstract*/[
      <<java>>/*namespace*/.<<lang>>/*namespace*/.<<Integer>>/*class*/,
      <<java>>/*namespace*/.<<lang>>/*namespace*/.<<Double>>/*class*/,
    ]
  ](
    <<elems>>/*parameter,readonly*/ = <<null>>/*keyword*/
  )
  <<println>>/*method,static*/(<<deriveDecoder>>/*method,static*/[<<MacroAnnotation>>/*class*/])
  <<println>>/*method,static*/(<<deriveEncoder>>/*method,static*/[<<MacroAnnotation>>/*class*/])
}