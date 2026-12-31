package tests.j

import javax.tools.Diagnostic
import javax.tools.DiagnosticListener
import javax.tools.JavaCompiler
import javax.tools.JavaFileObject
import javax.tools.StandardJavaFileManager
import javax.tools.ToolProvider

import scala.collection.mutable.ArrayBuffer

import scala.meta.internal.metals.Embedded
import scala.meta.internal.metals.EmptyWorkDoneProgress
import scala.meta.internal.metals.MetalsEnrichments.*

import com.sun.source.util.JavacTask
import munit.AnyFixture
import tests.FileLayout

class JavaStoreDiagnosticListener extends DiagnosticListener[JavaFileObject] {
  val diagnostics: ArrayBuffer[Diagnostic[? <: JavaFileObject]] =
    ArrayBuffer.empty[Diagnostic[? <: JavaFileObject]]
  override def report(diagnostic: Diagnostic[? <: JavaFileObject]): Unit = {
    diagnostics += diagnostic
  }
}

class HeaderCompilerSuite extends munit.FunSuite {
  private val COMPILER: JavaCompiler = ToolProvider.getSystemJavaCompiler()
  val fileManager: StandardJavaFileManager =
    COMPILER.getStandardFileManager(null, null, null)
  val tmp = new tests.TemporaryDirectoryFixture()
  override def munitFixtures: Seq[AnyFixture[?]] = List(tmp)

  def compileFiles(
      layout: String,
      options: List[String] = List(),
  ): List[Diagnostic[? <: JavaFileObject]] = {
    FileLayout.fromString(layout, root = tmp())
    val embedded = new Embedded(tmp(), EmptyWorkDoneProgress)
    val allOptions = List(
      // Match JavaPruneCompiler: unrelated host annotation processors must
      // not participate in the header-compilation task.
      "-proc:none",
      "-classpath",
      embedded.javaHeaderCompiler.toNIO.toString,
    ) ++ options
    val store = new JavaStoreDiagnosticListener()
    val paths = tmp().listRecursive
      .map(_.toNIO)
      .filter(_.toString.endsWith(".java"))
      .toList
    val files = fileManager.getJavaFileObjectsFromPaths(paths.asJava)
    val task = COMPILER
      .getTask(
        null,
        fileManager,
        store,
        allOptions.asJava,
        null,
        files,
      )
      .asInstanceOf[JavacTask]
    task.analyze()
    store.diagnostics.toList
  }

  def checkNoErrors(name: munit.TestOptions, layout: String)(using
      munit.Location
  ): Unit = {
    test(name) {
      val withPlugin =
        compileFiles(layout, options = List("-Xplugin:MetalsHeaderCompiler"))
      assert(clue(withPlugin).isEmpty)
      assert(clue(compileFiles(layout)).nonEmpty)
    }
  }

  def checkErrors(
      name: munit.TestOptions,
      layout: String,
      expectedDiagnostics: String,
  )(using munit.Location): Unit = {
    test(name) {
      val obtainedDiagnostics =
        compileFiles(layout, options = List("-Xplugin:MetalsHeaderCompiler"))
      assertNoDiff(obtainedDiagnostics.mkString("\n"), expectedDiagnostics)
    }
  }

  // Final constant-expression initializers remain in headers for javac to typecheck.
  // Exercise pruning of invalid non-final fields and method bodies here.
  checkNoErrors(
    "class",
    """|
       |/a/src/main/java/a/Example.java
       |package a;
       |
       |public class Example {
       | public int myIntField = "42";
       | public double myDoubleField = "42";
       | public float myFloatField = "42";
       | public long myLongField = "42";
       | public short myShortField = "42";
       | public byte myByteField = "42";
       | public char myCharField = "42";
       | public boolean myBooleanField = "42";
       | public String myStringField = "42";
       | public final int myIntMethod() { return "42"; }
       | public final double myDoubleMethod() { return "42"; }
       | public final float myFloatMethod() { return "42"; }
       | public final long myLongMethod() { return "42"; }
       | public final short myShortMethod() { return "42"; }
       | public final byte myByteMethod() { return "42"; }
       | public final char myCharMethod() { return "42"; }
       | public final boolean myBooleanMethod() { return "42"; }
       | public final String myStringMethod() { return 42; }
       | public final void myVoidMethod() { return "42"; }
       | enum MyEnum {
       |   ONE,
       |   TWO,
       |   THREE,
       | }
       | public MyEnum myEnumField = MyEnum.ONE;
       | public MyEnum myEnumMethod() { return MyEnum.ONE; }
       | public static class InnerClass {
       |   public double myDoubleMethod() { return "42"; }
       | }
       | public int anonymousClass() {
       |   return new Object() {
       |     public int myIntMethod() { return "42"; }
       |   }.myIntMethod();
       | }
       | public int lambda() {
       |   return () -> "42";
       | }
       |}
       |""".stripMargin,
  )

  checkNoErrors(
    "constructors",
    """|
       |/a/src/main/java/a/Example.java
       |package a;
       |
       |public class Example {
       | public String myStringField;
       | public Example(int n) {
       |   this.myStringField = n;
       | }
       |}
       |""".stripMargin,
  )

  test("explicit-constructor-invocations-remain-valid") {
    val layout = """|/example/Base.java
                    |package example;
                    |public class Base {
                    |  public Base(String value) {}
                    |  public Base(String value, Throwable cause) {}
                    |}
                    |/example/Derived.java
                    |package example;
                    |public class Derived extends Base {
                    |  public Derived(String value) { super(value); }
                    |  public Derived(String value, Throwable cause) {
                    |    super(value, cause);
                    |  }
                    |  public Derived() { this("default"); }
                    |}
                    |/example/Caller.java
                    |package example;
                    |public class Caller {
                    |  public Derived create() { return new Derived(); }
                    |}
                    |""".stripMargin
    assertEquals(compileFiles(layout), Nil)
    val errors = compileFiles(
      layout,
      options = List("-Xplugin:MetalsHeaderCompiler -keep-bodies:Caller.java"),
    ).filter(_.getKind == Diagnostic.Kind.ERROR)
    assertEquals(errors.map(_.getCode), Nil)
  }

  test("constructor-prologue-remains-valid") {
    assume(
      Runtime.version().feature() >= 25,
      "statements before super(...) require Java 25",
    )
    val layout = """|/example/Base.java
                    |package example;
                    |public class Base {
                    |  public Base(String value) {}
                    |}
                    |/example/Derived.java
                    |package example;
                    |public class Derived extends Base {
                    |  public Derived(String value) {
                    |    String trimmed = value.trim();
                    |    super(trimmed);
                    |    int pruned = "42";
                    |  }
                    |}
                    |""".stripMargin
    val errors = compileFiles(
      layout,
      options = List("-Xplugin:MetalsHeaderCompiler"),
    ).filter(_.getKind == Diagnostic.Kind.ERROR)
    assertEquals(errors.map(_.getCode), Nil)
  }

  for (
    (name, members) <- List(
      (
        "non-final",
        """int x;
          |Derived() { x = 1; super(); }""".stripMargin,
      ),
      (
        "final",
        """final int x;
          |final String y;
          |Derived() { x = 1; this.y = ""; super(); }""".stripMargin,
      ),
      (
        "pruned-in-other-constructor",
        """final int x;
          |final String y;
          |final boolean z;
          |Derived() { x = 1; this.y = ""; super(); z = true; }
          |Derived(int x) { super(); this.x = x; y = ""; z = true; }
          |Derived(String y) { this.x = 1; this.y = y; z = true; }
          |Derived(long x) { this((int) x); }""".stripMargin,
      ),
      (
        "local-variables",
        """final int x;
          |Derived(int x) { int y; y = 1; x = y; super(x); this.x = x; }
          |Derived() { int y; y = 1; x = y; super(y); }""".stripMargin,
      ),
      (
        "local-class",
        """final int x;
          |Derived() { record Local(int y) {} var l = new Local(1); x = 1; super(l.y()); }""".stripMargin,
      ),
      (
        "retained-local-assignment",
        """Derived() { final int y; int z = (y = 1); super(y + z); }
          |Derived(int x) { final int y; super(y = x); }
          |Derived(boolean b) {
          |  int y;
          |  int z = b ? (y = 1) : 0;
          |  y = 2;
          |  super(y + z);
          |}""".stripMargin,
      ),
      (
        "pattern-variables",
        """final int x;
          |Derived(Object value) {
          |  if (!(value instanceof Integer i)) throw new IllegalArgumentException();
          |  super(i);
          |  x = i;
          |}
          |Derived(Object value, int y) {
          |  if (value instanceof Integer i) { x = i; } else { x = y; throw new IllegalArgumentException(); }
          |  super(i);
          |}
          |Derived(Object value, String y) {
          |  if (value instanceof Integer i) { throw new IllegalArgumentException(); }
          |  int i = 1;
          |  super(i);
          |  x = i;
          |}""".stripMargin,
      ),
      (
        "branches",
        """final int x;
          |Derived(boolean b) {
          |  final int y;
          |  if (b) { x = 1; y = 1; } else { x = 2; y = 2; }
          |  super(y);
          |}
          |Derived(int value) {
          |  if (value < 0) { x = 0; throw new IllegalArgumentException(); }
          |  super();
          |  x = value;
          |}""".stripMargin,
      ),
    )
  ) test(s"early-field-assignment-$name") {
    assume(
      Runtime.version().feature() >= 25,
      "statements before super(...) require Java 25",
    )
    // Without Base(), dropping an explicit super(int) can't go unnoticed.
    val noArgConstructor =
      if (members.contains("super()")) "public Base() {}" else ""
    val layout =
      s"""|/example/Base.java
          |package example;
          |public class Base {
          |  $noArgConstructor
          |  public Base(int value) {}
          |}
          |/example/Derived.java
          |package example;
          |public class Derived extends Base {
          |$members
          |}
          |""".stripMargin
    assertEquals(compileFiles(layout), Nil)
    assertEquals(
      compileFiles(layout, options = List("-Xplugin:MetalsHeaderCompiler")),
      Nil,
    )
  }

  test("anonymous-class-initializer-in-constructor-call") {
    val layout = """|/example/Base.java
                    |package example;
                    |public class Base { public Base(Object value) {} }
                    |/example/Derived.java
                    |package example;
                    |public class Derived extends Base {
                    |  public Derived() {
                    |    super(new Object() {
                    |      final int x;
                    |      { x = 1; }
                    |    });
                    |  }
                    |}
                    |""".stripMargin
    assertEquals(compileFiles(layout), Nil)
    assertEquals(
      compileFiles(layout, options = List("-Xplugin:MetalsHeaderCompiler")),
      Nil,
    )
  }

  private val nonconstantPrimitiveFields = List(
    ("boolean", "Boolean.getBoolean(\"run\")", "RUN"),
    ("byte", "(byte) Integer.parseInt(\"1\")", "RUN != 0"),
    ("short", "(short) Integer.parseInt(\"1\")", "RUN != 0"),
    ("char", "(char) Integer.parseInt(\"1\")", "RUN != 0"),
    ("int", "Integer.parseInt(\"1\")", "RUN != 0"),
    ("long", "Long.parseLong(\"1\")", "RUN != 0"),
    ("float", "Float.parseFloat(\"1\")", "RUN != 0"),
    ("double", "Double.parseDouble(\"1\")", "RUN != 0"),
  ).map { (kind, initializer, condition) =>
    (kind, s"static final $kind RUN = $initializer;", condition)
  }

  for (
    (name, declarations, condition) <- nonconstantPrimitiveFields ++ List(
      (
        "blank-final",
        "static final boolean RUN; static { RUN = Boolean.getBoolean(\"run\"); }",
        "RUN",
      ),
      (
        "interface",
        "interface Flags { boolean RUN = Boolean.getBoolean(\"run\"); }",
        "Flags.RUN",
      ),
      (
        "annotated",
        """@java.lang.annotation.Target(java.lang.annotation.ElementType.TYPE_USE)
          |@interface Flag {}
          |static final @Flag boolean RUN = Boolean.getBoolean("run");""".stripMargin,
        "RUN",
      ),
      ("non-final", "static boolean RUN = Boolean.getBoolean(\"run\");", "RUN"),
      (
        "string",
        "static final String RUN = System.getProperty(\"run\");",
        "RUN != null",
      ),
    )
  ) test(s"field-initializer-nonconstant-$name") {
    val layout =
      s"""|/example/Base.java
          |package example;
          |public class Base {
          |  public Base() {}
          |  public Base(Runnable work) {}
          |}
          |/example/Derived.java
          |package example;
          |public class Derived extends Base {
          |  $declarations
          |  public Derived() { super(() -> { while ($condition) {} }); }
          |}
          |""".stripMargin
    assertEquals(compileFiles(layout), Nil)
    assertEquals(
      compileFiles(layout, options = List("-Xplugin:MetalsHeaderCompiler")),
      Nil,
    )
  }

  test("field-initializer-real-constant-remains-unreachable") {
    val layout = """|/example/Base.java
                    |package example;
                    |public class Base { public Base(Runnable work) {} }
                    |/example/Derived.java
                    |package example;
                    |public class Derived extends Base {
                    |  static final boolean RUN = false;
                    |  public Derived() { super(() -> { while (RUN) {} }); }
                    |}
                    |""".stripMargin
    for (options <- List(Nil, List("-Xplugin:MetalsHeaderCompiler"))) {
      val errors = compileFiles(layout, options)
        .filter(_.getKind == Diagnostic.Kind.ERROR)
      assertEquals(errors.map(_.getCode), List("compiler.err.unreachable.stmt"))
    }
  }

  test("field-initializer-instance-constants-retain-values") {
    val layout = """|/example/Example.java
                    |package example;
                    |public class Example {
                    |  final int A = 1;
                    |  final int B = 2;
                    |}
                    |/example/Caller.java
                    |package example;
                    |public class Caller extends Example {
                    |  void run(int value) {
                    |    switch (value) {
                    |      case A: break;
                    |      case B: break;
                    |    }
                    |  }
                    |}
                    |""".stripMargin
    assertEquals(compileFiles(layout), Nil)
    assertEquals(
      compileFiles(
        layout,
        options = List("-Xplugin:MetalsHeaderCompiler -keep-bodies:Caller.java"),
      ),
      Nil,
    )
  }

  test("retained-constructor-switch-preserves-constant-labels") {
    val layout = """|/example/Base.java
                    |package example;
                    |public class Base { public Base(int value) {} }
                    |/example/Derived.java
                    |package example;
                    |public class Derived extends Base {
                    |  static final int A = 1;
                    |  static final int B = A + 1;
                    |  public Derived(int value) {
                    |    super(switch (value) {
                    |      case A -> 1;
                    |      case B -> 2;
                    |      default -> 0;
                    |    });
                    |  }
                    |}
                    |""".stripMargin
    assertEquals(compileFiles(layout), Nil)
    val errors = compileFiles(
      layout,
      options = List("-Xplugin:MetalsHeaderCompiler"),
    ).filter(_.getKind == Diagnostic.Kind.ERROR)
    assertEquals(errors.map(_.getCode), Nil)
  }

  test("retained-constructor-preserves-imported-interface-string-constants") {
    val layout = """|/example/Labels.java
                    |package example;
                    |public interface Labels {
                    |  String A = "a";
                    |  String B = A + "b";
                    |}
                    |/example/Base.java
                    |package example;
                    |public class Base { public Base(int value) {} }
                    |/example/Derived.java
                    |package example;
                    |import static example.Labels.A;
                    |import static example.Labels.B;
                    |public class Derived extends Base {
                    |  public Derived(String value) {
                    |    super(switch (value) {
                    |      case A -> 1;
                    |      case B -> 2;
                    |      default -> 0;
                    |    });
                    |  }
                    |}
                    |""".stripMargin
    assertEquals(compileFiles(layout), Nil)
    assertEquals(
      compileFiles(layout, options = List("-Xplugin:MetalsHeaderCompiler")),
      Nil,
    )
  }

  checkNoErrors(
    "unrelated-nonconstant-initializers-remain-pruned",
    """|/example/Base.java
       |package example;
       |public class Base { public Base(int value) {} }
       |/example/Derived.java
       |package example;
       |public class Derived extends Base {
       |  static final int A = (int) (1L << 1);
       |  static final int B = true ? +A + 1 : -A;
       |  static final int UNUSED = method("bad argument");
       |  static int method(int value) { return value; }
       |  public Derived(int value) {
       |    super(switch (value) {
       |      case A -> 1;
       |      case B -> 2;
       |      default -> 0;
       |    });
       |  }
       |}
       |""".stripMargin,
  )

  test("compatible-constant-literals-retain-their-values") {
    val layout = """|/example/Constants.java
                    |package example;
                    |public interface Constants {
                    |  byte BYTE = 1;
                    |  short SHORT = 2;
                    |  char CHAR = 3;
                    |  int INT = 'a';
                    |  long LONG = 4;
                    |  float FLOAT = 5L;
                    |  double DOUBLE = 6.0f;
                    |  boolean BOOLEAN = true;
                    |  String TEXT = "text";
                    |}
                    |/example/Caller.java
                    |package example;
                    |public class Caller {
                    |  int use(int n) {
                    |    return switch (n) {
                    |      case Constants.BYTE -> 1;
                    |      case Constants.SHORT -> 2;
                    |      case Constants.CHAR -> 3;
                    |      case Constants.INT -> 4;
                    |      default -> 0;
                    |    };
                    |  }
                    |}
                    |""".stripMargin
    assertEquals(compileFiles(layout), Nil)
    assertEquals(
      compileFiles(
        layout,
        options = List("-Xplugin:MetalsHeaderCompiler -keep-bodies:Caller.java"),
      ),
      Nil,
    )
  }

  test("real-duplicate-constructor-case-labels-remain-errors") {
    val layout = """|/example/Base.java
                    |package example;
                    |public class Base { public Base(int value) {} }
                    |/example/Derived.java
                    |package example;
                    |public class Derived extends Base {
                    |  static final int A = 1;
                    |  static final int B = 1;
                    |  public Derived(int value) {
                    |    super(switch (value) {
                    |      case A -> 1;
                    |      case B -> 2;
                    |      default -> 0;
                    |    });
                    |  }
                    |}
                    |""".stripMargin
    val errors = compileFiles(
      layout,
      options = List("-Xplugin:MetalsHeaderCompiler"),
    ).filter(_.getKind == Diagnostic.Kind.ERROR)
    assertEquals(
      errors.map(_.getCode),
      List("compiler.err.duplicate.case.label"),
    )
  }

  test("qualified-super-constructor-remains-valid") {
    val layout = """|/example/Outer.java
                    |package example;
                    |public class Outer {
                    |  public class Inner { public Inner(String value) {} }
                    |}
                    |/example/Derived.java
                    |package example;
                    |public class Derived extends Outer.Inner {
                    |  public Derived(Outer outer) { outer.super("value"); }
                    |}
                    |""".stripMargin
    assertEquals(compileFiles(layout), Nil)
    assertEquals(
      compileFiles(layout, options = List("-Xplugin:MetalsHeaderCompiler")),
      Nil,
    )
  }

  test("kept-caller-constructor-errors-remain-errors") {
    val layout = """|/example/Base.java
                    |package example;
                    |public class Base { public Base(String value) {} }
                    |/example/Derived.java
                    |package example;
                    |public class Derived extends Base {
                    |  public Derived(String value) { super(value); }
                    |}
                    |/example/Caller.java
                    |package example;
                    |public class Caller {
                    |  public Derived create() { return new Derived(42); }
                    |}
                    |""".stripMargin
    val errors = compileFiles(
      layout,
      options = List("-Xplugin:MetalsHeaderCompiler -keep-bodies:Caller.java"),
    ).filter(_.getKind == Diagnostic.Kind.ERROR)
    assertEquals(errors.size, 1)
    assert(errors.head.getSource.getName.endsWith("Caller.java"))
    assertEquals(errors.head.getCode, "compiler.err.prob.found.req")
  }

  checkNoErrors(
    "interface",
    """|
       |/a/src/main/java/a/IExample.java
       |package a;
       |
       |public interface IExample {
       | default public int myIntMethod() { return "42"; }
       | default public double myDoubleMethod() { return "42"; }
       | default public float myFloatMethod() { return "42"; }
       | default public long myLongMethod() { return "42"; }
       | default public short myShortMethod() { return "42"; }
       | default public byte myByteMethod() { return "42"; }
       | default public char myCharMethod() { return "42"; }
       | default public boolean myBooleanMethod() { return "42"; }
       | default public String myStringMethod() { return 42; }
       | default public void myVoidMethod() { return "42"; }
       |}
       |""".stripMargin,
  )

  checkNoErrors(
    "annotation-interface",
    """|
       |/a/src/main/java/a/AnnotationExample.java
       |package a;
       |
       |public @interface AnnotationExample {
       |   abstract String value();
       |   String value2() default 42;
       |   InvokeSuper invokeSuper() default InvokeSuper.IF_DECLARED;
       |   enum InvokeSuper {
       |     IF_DECLARED,
       |     ALWAYS,
       |     NEVER,
       |   }
       |}
       |/a/src/main/java/a/AnnotationUsage.java
       |package a;
       |
       |public class AnnotationUsage {
       |   @AnnotationExample(value = "42")
       |   public void annotatedMethod() {
       |   }
       |}
       |""".stripMargin,
  )

  checkNoErrors(
    "static-init",
    """|
       |/a/src/main/java/a/StaticInitExample.java
       |package a;
       |
       |public class StaticInitExample {
       |   private static final String STRING;
       |   static {
       |     STRING = 42;
       |   }
       |}
       |""".stripMargin,
  )

}
