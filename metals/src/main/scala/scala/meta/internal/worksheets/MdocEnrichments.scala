package scala.meta.internal.worksheets

import scala.meta.internal.metals.MetalsEnrichments

import mdoc.interfaces.EvaluatedWorksheetStatement

object MdocEnrichments {

  /**
   * Determines whether or not an evaluated worksheet statement summary is
   * complete or not. If it is complete, it just returns the summary, otherwise
   * it will chop off the last 3 chars and replace them with … to signify
   * continuation
   */
  def truncatify(statement: EvaluatedWorksheetStatement): String = {
    if (statement.isSummaryComplete()) statement.prettySummary()
    else statement.prettySummary() + "…"
  }

  extension (statement: EvaluatedWorksheetStatement) {
    def prettyDetails(): String =
      MetalsEnrichments.filterANSIColorCodes(statement.details())
    def prettySummary(): String =
      MetalsEnrichments.filterANSIColorCodes(statement.summary())
  }

}
