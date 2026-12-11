package scala.meta.internal.mtags

import scala.reflect.internal.util.Position

import scala.meta.pc.RangeParams

/**
 * Enrichments that depend on the Scala 2 compiler, see the Scala 3 counterpart in `scala-3`.
 */
trait MtagsPlatformEnrichments {

  implicit class XtensionPositionMtags(pos: Position) {
    def encloses(other: Position): Boolean =
      pos.start <= other.start && pos.end >= other.end

    def encloses(other: RangeParams): Boolean =
      pos.start <= other.offset() && pos.end >= other.endOffset()

    def adjust(
        text: Array[Char],
        forRename: Boolean = false
    ): (Position, Boolean) = {
      val isBackticked = text(pos.start) == '`' &&
        text(pos.end - 1) == '`' &&
        pos.start != (pos.end - 1) // for one character names, e.g. `c`
      //                                                    start-^^-end
      lazy val backtickedSetter =
        text(pos.start) == '`' && text.length > pos.end + 4 && text
          .slice(pos.end + 1, pos.end + 4)
          .mkString == backtickedSetterEnding
      val isOldNameBackticked = text(pos.start) == '`' &&
        (text(pos.end - 1) != '`' || pos.start == (pos.end - 1)) &&
        text(pos.end + 1) == '`'
      if (isBackticked && forRename)
        (pos.withStart(pos.start + 1).withEnd(pos.end - 1), true)
      else if (backtickedSetter)
        (pos.withStart(pos.start + 1).withEnd(pos.end + 1), false)
      else if (isOldNameBackticked) // pos
        (pos.withEnd(pos.end + 2), false)
      else (pos, false)
    }
  }

  private val backtickedSetterEnding = "_=`"

  implicit class XtensionRangeParameters(pos: RangeParams) {
    def encloses(other: Position): Boolean =
      pos.offset <= other.start && pos.endOffset >= other.end
  }

}
