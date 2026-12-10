package scala.meta.internal.metals.mcp

import scala.annotation.targetName

import scala.meta.internal.metals.MetalsEnrichments.*
import scala.meta.io.AbsolutePath

import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.DiagnosticSeverity

object McpPrinter {
  extension (result: SymbolSearchResult) {
    def show: String = s"${result.symbolType.name} ${result.path}"
  }

  extension (result: SymbolInspectResult) {
    def show: String = {
      def showMembers(members: List[String]): String =
        if (members.isEmpty) ""
        else members.mkString("\n\t - ", "\n\t - ", "")
      def showAuxContext(auxilaryContext: String): String =
        if (auxilaryContext.isEmpty) ""
        else auxilaryContext.split('\n').map("\n\t" + _).mkString
      result match {
        case ObjectInspectResult(_, members, auxilaryContext) =>
          s"object ${result.name}${showMembers(members)}${showAuxContext(auxilaryContext)}"
        case ClassInspectResult(_, members, constructors, auxilaryContext) =>
          s"class ${result.name}${showMembers(constructors)}${showMembers(members)}${showAuxContext(auxilaryContext)}"
        case TraitInspectResult(_, members) =>
          s"trait ${result.name}${showMembers(members)}"
        case MethodInspectResult(_, signatures, kind) =>
          val kindString = kind match {
            case SymbolType.Constructor => "constructor"
            case SymbolType.Function => "function"
            case _ => "method"
          }
          signatures.map(s => s"$kindString $s").mkString("\n")
        case PackageInspectResult(_, members) =>
          s"package ${result.path}${showMembers(members)}"
        case _ => s"${result.symbolType.name} ${result.name}"
      }
    }
  }

  extension (result: Seq[SymbolSearchResult]) {
    def show: String = result.map(_.show).sorted.mkString("\n")
  }

  extension (result: GlobSearchResult) {
    def show: String = {
      // `McpQueryEngine.normalize` guarantees dedupe, cap and display order
      val body =
        if (result.results.isEmpty) "No symbols found."
        else result.results.map(_.show).mkString("\n")
      if (result.cappedByResultLimit)
        body + s"\n\n[Showing ${result.results.size} results; " +
          "additional matches may exist. Narrow the query.]"
      else if (result.searchBudgetExhausted)
        body + "\n\n[The search stopped early, matches may exist beyond it. " +
          "Use a longer or more specific query.]"
      else body
    }
  }

  extension (result: SymbolDocumentationSearchResult) {
    def show: String =
      result.documentation.getOrElse("Found symbol but no documentation")
  }

  extension (result: SymbolUsage) {
    def show(projectRoot: AbsolutePath): String =
      s"${result.path.toRelative(projectRoot)}:${result.line}"
  }

  extension (result: List[SymbolInspectResult]) {
    def ssorted: List[SymbolInspectResult] =
      result.sortBy(x => (x.symbolType.toString(), x.name))
    def show: String = ssorted.map(_.show).mkString("\n")
  }

  extension (result: List[SymbolUsage]) {
    def show(projectRoot: AbsolutePath): String =
      result.map(_.show(projectRoot)).sorted.mkString("\n")
  }

  extension (diagnostics: Seq[(AbsolutePath, Diagnostic)]) {
    def show(projectRoot: AbsolutePath, limit: Int): String =
      showCapped(diagnostics, limit)(_._2) { (path, diag) =>
        s"${path.toRelative(projectRoot)} ${showDiagnostic(diag)}"
      }

    def hasErrors: Boolean = diagnostics.exists { (_, diag) =>
      diag.getSeverity() == DiagnosticSeverity.Error
    }

    def hasWarnings: Boolean = diagnostics.exists { (_, diag) =>
      diag.getSeverity() == DiagnosticSeverity.Warning
    }
  }

  extension (diagnostics: Seq[Diagnostic]) {
    @targetName("showDiagnostics")
    def show(limit: Int): String =
      showCapped(diagnostics, limit)(identity)(showDiagnostic)

    @targetName("hasDiagnosticErrors")
    def hasErrors: Boolean = diagnostics.exists(
      _.getSeverity() == DiagnosticSeverity.Error
    )

    @targetName("hasDiagnosticWarnings")
    def hasWarnings: Boolean = diagnostics.exists(
      _.getSeverity() == DiagnosticSeverity.Warning
    )
  }

  private def showCapped[A](entries: Seq[A], limit: Int)(
      toDiagnostic: A => Diagnostic
  )(render: A => String): String = {
    val relevant = entries
      .filter { entry =>
        val severity = toDiagnostic(entry).getSeverity()
        severity == DiagnosticSeverity.Error ||
        severity == DiagnosticSeverity.Warning
      }
      // Errors first, so the cap never hides them behind warnings.
      .sortBy(toDiagnostic(_).getSeverity().getValue())
    val shown = relevant.take(limit.max(1))
    val output = shown.map(render).mkString("\n")
    if (relevant.size > shown.size)
      s"$output\n\n[Showing ${shown.size} of ${relevant.size} errors and warnings. " +
        "Fix these and compile again.]"
    else output
  }

  private def showDiagnostic(diagnostic: Diagnostic): String = {
    // LSP positions are 0-based; print 1-based like the compiler.
    val startLine = diagnostic.getRange().getStart().getLine() + 1
    val startColumn = diagnostic.getRange().getStart().getCharacter() + 1
    val endLine = diagnostic.getRange().getEnd().getLine() + 1
    val endColumn = diagnostic.getRange().getEnd().getCharacter() + 1
    val severityText = diagnostic.getSeverity() match {
      case DiagnosticSeverity.Error => "Error"
      case DiagnosticSeverity.Warning => "Warning"
      case DiagnosticSeverity.Information => "Info"
      case DiagnosticSeverity.Hint => "Hint"
      case null => "Unknown"
    }
    s"L$startLine:C$startColumn-L$endLine:C$endColumn: [$severityText]\n${diagnostic.getMessageAsString}"
  }
}
