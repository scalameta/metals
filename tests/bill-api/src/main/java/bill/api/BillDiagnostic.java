package bill.api;

/** A diagnostic reported by the {@link BillCompiler}. */
public final class BillDiagnostic {
  public enum Severity {
    ERROR,
    WARNING,
    INFO,
    HINT
  }

  public final String uri;
  public final Severity severity;
  public final int startLine;
  public final int startColumn;
  public final int endLine;
  public final int endColumn;
  public final String message;

  public BillDiagnostic(
      String uri,
      Severity severity,
      int startLine,
      int startColumn,
      int endLine,
      int endColumn,
      String message) {
    this.uri = uri;
    this.severity = severity;
    this.startLine = startLine;
    this.startColumn = startColumn;
    this.endLine = endLine;
    this.endColumn = endColumn;
    this.message = message;
  }
}
