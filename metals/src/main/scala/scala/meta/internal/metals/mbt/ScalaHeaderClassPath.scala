package scala.meta.internal.metals.mbt

import java.nio.file.Path

import scala.meta.internal.jdk.CollectionConverters.*
import scala.meta.internal.jmbt.Mbt
import scala.meta.internal.jsemanticdb.Semanticdb.SymbolInformation.Kind
import scala.meta.internal.mtags.Symbol

import com.google.common.base.Supplier
import com.google.common.collect.ImmutableList
import com.google.turbine.binder.ClassPath
import com.google.turbine.binder.bound.ModuleInfo
import com.google.turbine.binder.bytecode.BytecodeBoundClass
import com.google.turbine.binder.env.CompoundEnv
import com.google.turbine.binder.env.Env
import com.google.turbine.binder.lookup.CompoundTopLevelIndex
import com.google.turbine.binder.lookup.SimpleTopLevelIndex
import com.google.turbine.binder.lookup.TopLevelIndex
import com.google.turbine.binder.sym.ClassSymbol
import com.google.turbine.binder.sym.ModuleSymbol
import com.google.turbine.bytecode.ClassFile
import com.google.turbine.bytecode.ClassFile.InnerClass
import com.google.turbine.bytecode.ClassWriter
import com.google.turbine.model.TurbineFlag

/**
 * The name of a class that is compiled from Scala.
 *
 * @param outer the binary name of the enclosing class and the name inside of it.
 */
final case class ScalaHeaderClass(
    binaryName: String,
    isInterface: Boolean,
    outer: Option[(String, String)] = None,
) {
  def access: Int =
    if (isInterface)
      TurbineFlag.ACC_PUBLIC | TurbineFlag.ACC_INTERFACE |
        TurbineFlag.ACC_ABSTRACT
    else TurbineFlag.ACC_PUBLIC
}

object ScalaHeaderClass {

  /**
   * Only includes classes that javac can load from an outline afterwards. The
   * other ones stay `Object` in headers, since a missing class is reported even
   * if a value is only passed around.
   *
   * It's not possible for classes nested in objects, for example enum cases with
   * parameters. They are static in Java, and javac looks for a classfile of a
   * static class if it sees it in a header before the outline of the outer class.
   * Classes nested in traits are also static in outlines.
   */
  def fromSymbols(
      symbols: collection.Seq[Mbt.SymbolInformation]
  ): Set[ScalaHeaderClass] = {
    val kinds = symbols.collect {
      case info if isClassLike(info.getKind()) =>
        info.getSymbol() -> info.getKind()
    }.toMap

    def isSupported(sym: Symbol): Boolean =
      isJavaName(sym.displayName) &&
        (sym.isToplevel ||
          sym.isType && kinds.get(sym.owner.value).contains(Kind.CLASS) &&
          isSupported(sym.owner))

    def binaryName(sym: Symbol) =
      sym.binaryName.stripPrefix(Symbol.EmptyPackage.value)

    for {
      (symbol, kind) <- kinds.toSet
      sym = Symbol(symbol)
      if isSupported(sym)
      name = binaryName(sym)
      outer = Option.when(!sym.isToplevel)(
        binaryName(sym.owner) -> sym.displayName
      )
      header <- kind match {
        case Kind.OBJECT =>
          // `Foo` has the static forwarders, unless it's the companion class.
          val hasCompanion = kinds.contains(symbol.stripSuffix(".") + "#")
          ScalaHeaderClass(name + "$", isInterface = false) ::
            Option
              .when(!hasCompanion)(ScalaHeaderClass(name, isInterface = false))
              .toList
        case _ =>
          List(ScalaHeaderClass(name, isInterface = kind == Kind.TRAIT, outer))
      }
    } yield header
  }

  private def isClassLike(kind: Kind): Boolean =
    kind == Kind.CLASS || kind == Kind.TRAIT || kind == Kind.OBJECT

  private def isJavaName(name: String): Boolean =
    name.nonEmpty && name.forall(Character.isJavaIdentifierPart)
}

/**
 * Adds Scala classes from the workspace to a classpath for Turbine. Otherwise,
 * it replaces them with `Object` in the headers of Java classes.
 *
 * Turbine only needs to know that a class exists to write its name in a header,
 * so the classes are empty and don't have any parents. They are never returned to
 * javac, which reads the outlines instead. Classes in `underlying` take precedence.
 */
class ScalaHeaderClassPath(
    underlying: ClassPath,
    scalaClasses: Iterable[ScalaHeaderClass],
) extends ClassPath {

  private val nestedClasses: Map[String, Iterable[ScalaHeaderClass]] =
    (for {
      c <- scalaClasses
      (outer, _) <- c.outer
    } yield outer -> c).groupMap(_._1)(_._2)

  private val classes: Map[ClassSymbol, Supplier[BytecodeBoundClass]] =
    scalaClasses.map { c =>
      val symbol = new ClassSymbol(c.binaryName)
      symbol -> BytecodeBoundClass.`lazy`(
        symbol,
        () => classfile(c),
        combinedEnv,
        Path.of("scala-headers"),
      )
    }.toMap

  private lazy val combinedEnv: Env[ClassSymbol, BytecodeBoundClass] = {
    val scalaEnv = new Env[ClassSymbol, BytecodeBoundClass] {
      override def get(symbol: ClassSymbol): BytecodeBoundClass =
        classes.get(symbol).map(_.get()).orNull
    }
    CompoundEnv
      .of[ClassSymbol, BytecodeBoundClass](scalaEnv)
      .append(underlying.env())
  }

  private val combinedIndex: TopLevelIndex =
    CompoundTopLevelIndex.of(
      underlying.index(),
      SimpleTopLevelIndex.of(
        scalaClasses
          .filter(_.outer.isEmpty)
          .map(c => new ClassSymbol(c.binaryName))
          .asJava
      ),
    )

  override def env(): Env[ClassSymbol, BytecodeBoundClass] = combinedEnv
  override def index(): TopLevelIndex = combinedIndex
  override def moduleEnv(): Env[ModuleSymbol, ModuleInfo] =
    underlying.moduleEnv()
  override def resource(path: String): Supplier[Array[Byte]] =
    underlying.resource(path)

  private def classfile(c: ScalaHeaderClass): Array[Byte] = {
    val innerClasses = for {
      inner <- c +: nestedClasses.getOrElse(c.binaryName, Nil).toList
      (outer, name) <- inner.outer
    } yield new InnerClass(inner.binaryName, outer, name, inner.access)
    ClassWriter.writeClass(
      new ClassFile(
        /* access = */ c.access,
        /* majorVersion = */ 52,
        /* name = */ c.binaryName,
        /* signature = */ null,
        /* superClass = */ ClassSymbol.OBJECT.binaryName(),
        /* interfaces = */ ImmutableList.of(),
        /* permits = */ ImmutableList.of(),
        /* methods = */ ImmutableList.of(),
        /* fields = */ ImmutableList.of(),
        /* annotations = */ ImmutableList.of(),
        /* innerClasses = */ innerClasses.asJava,
        /* typeAnnotations = */ ImmutableList.of(),
        /* module = */ null,
        /* nestHost = */ null,
        /* nestMembers = */ ImmutableList.of(),
        /* record = */ null,
        /* transitiveJar = */ null,
      )
    )
  }
}
