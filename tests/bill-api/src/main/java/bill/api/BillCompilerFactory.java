package bill.api;

/** Creates the {@link BillCompiler}, it is looked up with the {@link java.util.ServiceLoader}. */
public interface BillCompilerFactory {

  /**
   * Creates a compiler that uses the given classpath and writes the classes to the output
   * directory.
   */
  BillCompiler create(String classpath, String outDir);
}
