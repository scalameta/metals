package bill.api;

/** A diagnostic reported by the {@link BillCompiler}. */
public record BillDiagnostic(
    String uri,
    Severity severity,
    int startLine,
    int startColumn,
    int endLine,
    int endColumn,
    String message) {

  public enum Severity {
    ERROR,
    WARNING,
    INFO,
    HINT
  }
}
