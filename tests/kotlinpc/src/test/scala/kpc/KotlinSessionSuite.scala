package kpc

import java.nio.file.Files
import java.nio.file.Paths
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

import scala.jdk.CollectionConverters._
import scala.util.Using

import scala.meta.internal.kpc.KotlinCompilerSession
import scala.meta.internal.kpc.KotlinPresentationCompiler
import scala.meta.internal.metals.CompilerOffsetParams
import scala.meta.internal.metals.CompilerVirtualFileParams
import scala.meta.internal.pc.PresentationCompilerConfigImpl
import scala.meta.pc.CancelToken

/** Edits, buffers, diagnostics, cancellation and restarts. */
class KotlinSessionSuite extends BaseKotlinPCSuite {

  test("diagnostics") {
    val text = main.replace("  val sb", "  val bad: Int = \"oops\"\n  val sb")
    assertEquals(
      errors(mainPath, text),
      List(
        "INITIALIZER_TYPE_MISMATCH: Initializer type mismatch: expected 'Int', actual 'String'."
      ),
    )
  }

  test("did-change-without-diagnostics") {
    val renamed = model.replace("fun greet(", "fun welcome(") +
      "val bad: Int = \"oops\"\n"
    val params = CompilerVirtualFileParams(modelPath.toUri, renamed)
    try {
      assertEquals(pc.didChange(params).get().asScala.toList, Nil)
      // The edit is recorded: Main.kt sees the new name.
      val text = main.replace("  val sb", "  welc@@\n  val sb")
      assertEquals(completions(text), List("welcome"))
    } finally syncSession()
  }

  test("buffer-edit-in-another-file") {
    // `greet` is renamed in the open Model.kt buffer; Main.kt must see it.
    pc.didChange(
      changed(
        modelPath.toUri,
        model.replace("fun greet(", "fun welcome("),
      )
    ).get()
    assertEquals(
      errors(mainPath, main),
      List("UNRESOLVED_REFERENCE: Unresolved reference 'greet'."),
    )
    pc.didChange(changed(modelPath.toUri, model)).get()
    assertEquals(errors(mainPath, main), Nil)
  }

  test("buffer-changes-apply-in-call-order") {
    // The second call must see the first one, without waiting for it.
    pc.didChange(
      changed(
        modelPath.toUri,
        model.replace("fun greet(", "fun welcome("),
      )
    )
    assertEquals(
      errors(mainPath, main),
      List("UNRESOLVED_REFERENCE: Unresolved reference 'greet'."),
    )
    pc.didChange(changed(modelPath.toUri, model)).get()
  }

  test("close-drops-unsaved-edits") {
    pc.didChange(
      changed(
        modelPath.toUri,
        model.replace("fun greet(", "fun welcome("),
      )
    ).get()
    pc.didClose(modelPath.toUri)
    assertEquals(errors(mainPath, main), Nil)
  }

  test("timeout-of-queued-hover") {
    val busy = Executors.newSingleThreadExecutor()
    val release = new CountDownLatch(1)
    busy.execute(() => release.await())
    val other = KotlinPresentationCompiler()
      .withLogger(logger)
      .withExecutorService(busy)
      .withConfiguration(
        PresentationCompilerConfigImpl(
          timeoutDelay = 100,
          timeoutUnit = TimeUnit.MILLISECONDS,
        )
      )
      .newInstance(
        "timeout",
        List(stdlib).asJava,
        Nil.asJava,
        () => List(modelPath, mainPath).asJava,
      )
    try {
      val hover = other.hover(at(mainPath, caret(main, "eet(u)")))
      assert(!hover.get(10, TimeUnit.SECONDS).isPresent)
    } finally {
      release.countDown()
      other.shutdown()
      busy.shutdown()
    }
  }

  test("fallback-stdlib-for-missing-stdlib-jar") {
    val other = KotlinPresentationCompiler()
      .withLogger(logger)
      .newInstance(
        "missing",
        List(Paths.get("missing", "kotlin-stdlib-2.0.0.jar")).asJava,
        Nil.asJava,
        () => List(modelPath, mainPath).asJava,
      )
    try assertEquals(errors(mainPath, main, other), Nil)
    finally other.shutdown()
  }

  test("no-session-after-shutdown") {
    val other = KotlinPresentationCompiler()
      .withLogger(logger)
      .newInstance(
        "other",
        List(stdlib).asJava,
        Nil.asJava,
        () => List(modelPath, mainPath).asJava,
      )
    val params = at(mainPath, caret(main, "eet(u)"))
    assert(other.hover(params).get().isPresent)
    other.shutdown()
    assert(!other.hover(params).get().isPresent)
  }

  test("disk-change-of-unopened-file") {
    val other = KotlinPresentationCompiler()
      .withLogger(logger)
      .newInstance(
        "disk",
        List(stdlib).asJava,
        Nil.asJava,
        () => List(modelPath, mainPath).asJava,
      )
    def diskErrors() = other
      .didChange(changed(mainPath.toUri, main))
      .get()
      .asScala
      .map(_.getCode.getLeft)
      .toList
    assertEquals(diskErrors(), Nil)
    write("demo/Model.kt", model.replace("fun greet(", "fun welcome("))
    try assertEquals(diskErrors(), List("UNRESOLVED_REFERENCE"))
    finally {
      write("demo/Model.kt", model)
      other.shutdown()
    }
  }

  test("body-edit-definition-in-same-file") {
    syncSession()
    val edited = model.replace("\"Hi ${u.name}\"", "\"Hello ${u.name}\"")
    val result =
      pc.definition(at(modelPath, caret(edited, "ame}"))).get()
    val List(location) = result.locations.asScala.toList
    assertEquals(location.getUri, modelPath.toUri.toString)
    assertEquals(location.getRange.getStart.getLine, 3)
    pc.didChange(changed(modelPath.toUri, model)).get()
  }

  test("deleted-declaration-in-same-file") {
    syncSession()
    // The session still has `greet`; only a rebuild drops it.
    val edited = model
      .replace("fun greet(u: User): String = \"Hi ${u.name}\"\n", "")
      .replace("age >= 18", "greet(this).isEmpty()")
    assertEquals(
      errors(modelPath, edited),
      List("UNRESOLVED_REFERENCE: Unresolved reference 'greet'."),
    )
    pc.didChange(changed(modelPath.toUri, model)).get()
  }

  test("rename-with-spaces-in-same-file") {
    syncSession()
    val v1 = model
      .replace("fun greet(", "fun `gr eet`(")
      .replace("age >= 18", "`gr eet`(this).isEmpty()")
    for (name <- List("`greet`", "`gr  eet`")) {
      assertEquals(errors(modelPath, v1), Nil)
      val v2 = v1.replace("fun `gr eet`(", s"fun $name(")
      assertEquals(
        errors(modelPath, v2),
        List("UNRESOLVED_REFERENCE: Unresolved reference 'gr eet'."),
      )
    }
    pc.didChange(changed(modelPath.toUri, model)).get()
  }

  test("definition-through-another-file-after-body-edit") {
    val withMake = main + "fun make() = User(\"A\", 1)\n"
    pc.didChange(changed(mainPath.toUri, withMake)).get()
    val v1 = model.replace("  fun isAdult", "  init {\n  }\n  fun isAdult")
    pc.didChange(changed(modelPath.toUri, v1)).get()
    // A body edit above `isAdult`, and a use of it through Main.kt's `make`.
    val v2 = v1
      .replace("  init {\n  }", "  init {\n\n\n\n  }")
      .replace("\"Hi ${u.name}\"", "\"Hi ${make().isAdult()}\"")
    val result = pc.definition(at(modelPath, caret(v2, "sAdult()}"))).get()
    val List(location) = result.locations.asScala.toList
    assertEquals(location.getRange.getStart.getLine, 9)
    pc.didChange(changed(mainPath.toUri, main)).get()
    syncSession()
  }

  test("declaration-moved-into-comment") {
    syncSession()
    val v1 = (model + "// note\nclass Gone\n")
      .replace("\"Hi ${u.name}\"", "\"Hi ${Gone()}\"")
    assertEquals(errors(modelPath, v1), Nil)
    val v2 = v1.replace("// note\nclass Gone", "// note class Gone")
    assertEquals(
      errors(modelPath, v2),
      List("UNRESOLVED_REFERENCE: Unresolved reference 'Gone'."),
    )
    pc.didChange(changed(modelPath.toUri, model)).get()
  }

  test("sealed-inheritor-in-another-file-after-edit") {
    val v1 = model + "class Child : Base\n"
    syncWith(main + "sealed interface Base\n", v1)
    assertEquals(errors(modelPath, v1 + "\n"), Nil)
    syncWith(main, model)
  }

  test("removed-body-makes-method-abstract") {
    val v1 = model + "interface I { fun f() {} }\nclass C : J\n"
    syncWith(main + "interface J : I\n", v1)
    assertEquals(errors(modelPath, v1), Nil)
    val v2 = v1.replace("fun f() {}", "fun f()")
    assertEquals(
      errors(modelPath, v2).map(_.takeWhile(_ != ':')),
      List("ABSTRACT_MEMBER_NOT_IMPLEMENTED"),
    )
    syncWith(main, model)
  }

  test("internal-in-another-file-after-edit") {
    val v1 = model.replace("\"Hi ${u.name}\"", "\"Hi ${secret()}\"")
    syncWith(main + "internal fun secret() = 1\n", v1)
    assertEquals(errors(modelPath, v1 + "\n"), Nil)
    syncWith(main, model)
  }

  /** A token that reports a cancel from its check number `checks` on. */
  private def cancelledAfter(checks: Int): CancelToken = new CancelToken {
    private val count = new AtomicInteger
    def onCancel(): CompletionStage[java.lang.Boolean] = new CompletableFuture
    def checkCanceled(): Unit = ()
    override def isCanceled(): Boolean = count.getAndIncrement() >= checks
  }

  test("cancelled-request-skips-session-build") {
    // The first step after the cancel check reads the source list.
    val session = new KotlinCompilerSession(
      List(stdlib),
      () => fail("built a session for a cancelled request"),
      Paths.get(System.getProperty("java.home")),
    )
    try {
      session.update(mainPath, main)
      val result = session.withFile[Unit](mainPath, main, () => true) {
        (_, _) => fail("analyzed a cancelled request")
      }
      assertEquals(result, None)
    } finally session.shutdown()
  }

  test("cancelled-before-analysis") {
    // The session reads the token once, before it builds or reuses a snapshot.
    val params =
      at(mainPath, caret(main, "eet(u)")).copy(token = cancelledAfter(1))
    assert(!pc.hover(params).get().isPresent)
  }

  test("restart-reads-new-library-functions") {
    val lib = Files.createTempDirectory("kotlinpc-lib")
    val other = KotlinPresentationCompiler()
      .withLogger(logger)
      .newInstance(
        "restart",
        List(stdlib, lib).asJava,
        Nil.asJava,
        () => List(modelPath, mainPath).asJava,
      )
    // The first request reads the library names of the whole classpath.
    val unqualified = main.replace("  val sb", "  printl@@\n  val sb")
    def delays() = completions(importing("kotlinx.coroutines.dela@@"), other)
    try {
      assertEquals(completions(unqualified, other), List("println"))
      assertEquals(delays(), Nil)
      for (
        file <- List(
          "kotlinx/coroutines/DelayKt.class",
          "META-INF/kotlinx-coroutines-core.kotlin_module",
        )
      ) {
        Files.createDirectories(lib.resolve(file).getParent)
        Using.resource(getClass.getClassLoader.getResourceAsStream(file))(
          Files.copy(_, lib.resolve(file))
        )
      }
      other.restart()
      assertEquals(delays().distinct, List("delay"))
    } finally other.shutdown()
  }

  test("target-without-stdlib-gets-kotlin-stdlib-only") {
    val other = KotlinPresentationCompiler()
      .withLogger(logger)
      .newInstance(
        "no-stdlib",
        Nil.asJava,
        Nil.asJava,
        () => List(modelPath, mainPath).asJava,
      )
    val text = main.replace(
      "package demo\n",
      "package demo\nimport kotlinx.coroutines.delay\n",
    )
    try
      assertEquals(
        errors(mainPath, text, other),
        List("UNRESOLVED_IMPORT: Unresolved reference 'kotlinx'."),
      )
    finally other.shutdown()
  }

  test("compiler-options") {
    val text =
      """|package demo
         |
         |@RequiresOptIn(level = RequiresOptIn.Level.ERROR)
         |annotation class Exp
         |
         |@Exp fun exp(): Int = 1
         |fun use(): Int = exp()
         |""".stripMargin
    val path = write("demo/OptIn.kt", text)
    def withOptions(options: List[String]) =
      KotlinPresentationCompiler().newInstance(
        "opt-in",
        List(stdlib).asJava,
        options.asJava,
        () => List(path).asJava,
      )
    val plain = withOptions(Nil)
    val optIn = withOptions(List(null, "-Xunknown-option", "-opt-in=demo.Exp"))
    try {
      assertEquals(
        errors(path, text, plain),
        List(
          "OPT_IN_USAGE_ERROR: This declaration needs opt-in. Its usage must be marked with '@demo.Exp' or '@OptIn(demo.Exp::class)'"
        ),
      )
      assertEquals(errors(path, text, optIn), Nil)
    } finally {
      plain.shutdown()
      optIn.shutdown()
    }
  }
}
