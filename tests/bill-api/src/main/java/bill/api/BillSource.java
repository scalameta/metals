package bill.api;

/** A source file passed to the {@link BillCompiler}. */
public record BillSource(String uri, String text) {}
