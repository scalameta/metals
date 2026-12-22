package bill.api;

import java.util.List;

/**
 * The compiler used by Bill.
 *
 * <p>It is written in Java and has no dependencies, because it is the only part of the compiler
 * that is shared between the classloader of Bill and the one of the compiler.
 */
public interface BillCompiler {

  /** Compiles all the sources and returns the diagnostics that have a position. */
  List<BillDiagnostic> compile(List<BillSource> sources);

  /** Tells whether the last compilation reported errors. */
  boolean hasErrors();
}
