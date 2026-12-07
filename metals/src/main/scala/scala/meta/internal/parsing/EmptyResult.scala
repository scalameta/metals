package scala.meta.internal.parsing

import scala.meta.Position

enum EmptyResult {
  case Unchanged, NoMatch
}

object EmptyResult {
  def unchanged: Either[EmptyResult, Position] = Left(Unchanged)
  def noMatch: Either[EmptyResult, Position] = Left(NoMatch)
}
