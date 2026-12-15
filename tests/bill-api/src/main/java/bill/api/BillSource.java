package bill.api;

/** A source file passed to the {@link BillCompiler}. */
public final class BillSource {
  public final String uri;
  public final String text;

  public BillSource(String uri, String text) {
    this.uri = uri;
    this.text = text;
  }
}
