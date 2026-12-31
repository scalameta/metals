package scala.meta.internal.metals.mbt

import java.net.URI

import scala.collection.concurrent.TrieMap
import scala.reflect.NameTransformer
import scala.util.Try
import scala.util.control.NonFatal

import scala.meta.*
import scala.meta.internal.metals.ScalaVersions
import scala.meta.io.AbsolutePath

/**
 * Generates Java source outlines from Scala sources so that the Java
 * presentation compiler can resolve Scala symbols without compiled classfiles.
 *
 * The outlines approximate the Java view of the Scala bytecode:
 *  - a class or trait becomes a Java class or interface with the same name,
 *  - an object `Foo` becomes a module class `Foo$` with a `MODULE$` field,
 *    and a mirror class `Foo` with static forwarders,
 *  - `val`/`var`/`def` members become methods, case class parameters become
 *    accessors,
 *  - an enum becomes an abstract class and an object, see `Generator.desugarEnums`.
 *
 * Types are translated syntactically since there is no typer available, so
 * the result is best-effort. Types that are not known are emitted as names that
 * don't resolve. Javac reports those inside the outline, which is never shown to
 * the user, and stays silent where the member is used.
 *
 * It's also not known whether the first parent of a class is a class or a
 * trait, so it's emitted as both, see `Generator.parents`.
 */
object ScalaJavaOutlineGenerator {

  /**
   * @param packageName dot-separated Java package name, empty for the default package.
   * @param className the simple name of the top-level Java class, for example `Foo$`.
   * @param text the Java source code of the outline.
   * @param origins maps a line in `text` to the name of the Scala definition
   *                it was generated from. Members that are only in the outline
   *                have the position of their class or object.
   */
  final case class JavaOutline(
      packageName: String,
      className: String,
      text: String,
      origins: Map[Int, Position],
  ) {
    def binaryName: String =
      if (packageName.isEmpty) className else s"$packageName.$className"

    def semanticdbPackage: String =
      if (packageName.isEmpty) "_empty_/"
      else packageName.replace('.', '/') + "/"

    /** The SemanticDB symbol of the Scala definition this outline represents. */
    def semanticdbSymbol: String =
      if (className.endsWith("$"))
        s"$semanticdbPackage${className.stripSuffix("$")}."
      else s"$semanticdbPackage$className#"
  }

  /** Returns `None` if the source has syntax errors. */
  def generate(
      path: String,
      text: String,
      scalaVersion: String,
  ): Option[List[JavaOutline]] =
    try {
      parse(path, text).map(source =>
        Generator.packageOutlines(
          source.stats,
          Scope(
            seqPackage(scalaVersion),
            ScalaVersions.isScala3Version(scalaVersion),
          ),
        )
      )
    } catch {
      case NonFatal(e) =>
        scribe.debug(s"Failed to generate Java outline for $path", e)
        None
    }

  /** The package of `Seq`, `IndexedSeq` and varargs, immutable since 2.13. */
  private def seqPackage(scalaVersion: String): String =
    ScalaVersions.scalaBinaryVersionFromFullVersion(scalaVersion) match {
      case "2.11" | "2.12" => "scala.collection"
      case _ => "scala.collection.immutable"
    }

  private val dialectsToTry =
    List(dialects.Scala3, dialects.Scala213Source3, dialects.Scala212)

  private def parse(path: String, text: String): Option[Source] = {
    val input = Input.VirtualFile(path, text)
    dialectsToTry.view
      .map(dialect => dialect(input).parse[Source].toOption)
      .collectFirst { case Some(source) => source }
  }

  private val javaKeywords = Set(
    "abstract", "assert", "boolean", "break", "byte", "case", "catch", "char",
    "class", "const", "continue", "default", "do", "double", "else", "enum",
    "extends", "final", "finally", "float", "for", "goto", "if", "implements",
    "import", "instanceof", "int", "interface", "long", "native", "new",
    "package", "private", "protected", "public", "return", "short", "static",
    "strictfp", "super", "switch", "synchronized", "this", "throw", "throws",
    "transient", "try", "void", "volatile", "while", "true", "false", "null",
  )

  // Not allowed as names of types, but valid for methods and parameters.
  private val javaRestrictedTypeNames =
    Set("var", "record", "yield", "sealed", "permits")

  private val primitives = Map(
    "Int" -> "int",
    "Long" -> "long",
    "Short" -> "short",
    "Byte" -> "byte",
    "Char" -> "char",
    "Boolean" -> "boolean",
    "Double" -> "double",
    "Float" -> "float",
  )

  // Types that are available in Scala without an import, but not in Java.
  private val scalaDefaultTypes = Map(
    "Any" -> "java.lang.Object",
    "AnyRef" -> "java.lang.Object",
    "AnyVal" -> "java.lang.Object",
    "Nothing" -> "scala.runtime.Nothing$",
    "Null" -> "scala.runtime.Null$",
    "String" -> "java.lang.String",
    "Option" -> "scala.Option",
    "Some" -> "scala.Some",
    "Product" -> "scala.Product",
    "Serializable" -> "java.io.Serializable",
    "Equals" -> "scala.Equals",
    "PartialFunction" -> "scala.PartialFunction",
    "Either" -> "scala.util.Either",
    "Left" -> "scala.util.Left",
    "Right" -> "scala.util.Right",
    "BigInt" -> "scala.math.BigInt",
    "BigDecimal" -> "scala.math.BigDecimal",
    "Ordering" -> "scala.math.Ordering",
    "Ordered" -> "scala.math.Ordered",
    "Numeric" -> "scala.math.Numeric",
    "Throwable" -> "java.lang.Throwable",
    "Exception" -> "java.lang.Exception",
    "RuntimeException" -> "java.lang.RuntimeException",
    "Error" -> "java.lang.Error",
    "IllegalArgumentException" -> "java.lang.IllegalArgumentException",
    "IllegalStateException" -> "java.lang.IllegalStateException",
    "Iterable" -> "scala.collection.Iterable",
    "Iterator" -> "scala.collection.Iterator",
    "List" -> "scala.collection.immutable.List",
    "Vector" -> "scala.collection.immutable.Vector",
    "Map" -> "scala.collection.immutable.Map",
    "Set" -> "scala.collection.immutable.Set",
    "Range" -> "scala.collection.immutable.Range",
    "StringBuilder" -> "scala.collection.mutable.StringBuilder",
  )

  // `Any` or `AnyRef` are not included, since they are not classes in Java.
  private val shadowableTypes =
    scalaDefaultTypes.collect {
      case (name, javaName) if javaName.endsWith(s".$name") => name
    }.toSet ++ Set("Seq", "IndexedSeq")

  private val shadowedTypesCache = TrieMap.empty[String, Set[String]]

  /**
   * Default types that are replaced by a wildcard import of `pkg`. It's only
   * known for the JDK and the Scala library, which Metals itself runs with.
   */
  private def shadowedTypes(pkg: String): Set[String] = {
    def exists(name: String): Boolean =
      Try(
        Class.forName(s"$pkg.$name", false, getClass.getClassLoader)
      ).isSuccess
    if (List("java.", "javax.", "scala.").exists(pkg.startsWith))
      shadowedTypesCache.getOrElseUpdate(pkg, shadowableTypes.filter(exists))
    else Set.empty
  }

  private val objectMembers = Set(
    "toString", "hashCode", "equals", "getClass", "notify", "notifyAll", "wait",
    "clone", "finalize", "eq", "ne", "synchronized", "isInstanceOf",
    "asInstanceOf",
  )

  private val productMembers = Set(
    "productArity", "productElement", "productIterator", "productPrefix",
    "canEqual",
  )

  private val ObjectType = "java.lang.Object"
  // Intentionally doesn't resolve, see the comment at the top.
  private val UnknownType = "UnknownScalaType"

  private def isValidJavaName(name: String): Boolean =
    !javaKeywords.contains(name) && name.nonEmpty &&
      Character.isJavaIdentifierStart(name.head) &&
      name.forall(Character.isJavaIdentifierPart)

  private def isValidJavaTypeName(name: String): Boolean =
    isValidJavaName(name) && !javaRestrictedTypeNames.contains(name)

  private def isPrivate(mods: List[Mod]): Boolean =
    mods.exists {
      case Mod.Private(_: Name.Anonymous | _: Term.This) => true
      case _ => false
    }

  private def isCase(c: Defn.Class): Boolean =
    c.mods.exists(_.is[Mod.Case])

  // Marks a class that comes from an enum or one of its cases. It can't clash with
  // an annotation, since `enum` is a keyword.
  private val EnumMod = Mod.Annot(
    Init(Type.Name("enum"), Name.Anonymous(), Seq.empty[Term.ArgClause])
  )

  private def isEnum(c: Defn.Class): Boolean =
    c.mods.exists {
      case Mod.Annot(init) =>
        init.tpe match {
          case Type.Name("enum") => true
          case _ => false
        }
      case _ => false
    }

  /** Where a type is used, which affects how primitives and `Unit` are emitted. */
  private sealed trait TypePosition
  private case object ValuePosition extends TypePosition
  private case object ReturnPosition extends TypePosition
  private case object TypeArgPosition extends TypePosition

  /**
   * Names in scope for the current definition.
   *
   * @param seqPackage see `ScalaJavaOutlineGenerator.seqPackage`.
   * @param isScala3 if the source is compiled with Scala 3.
   * @param types maps a simple type name to how it should be written in Java.
   * @param wildcardTypes same as `types`, but for names from wildcard imports,
   *                      which have a lower precedence.
   * @param wildcards packages with all their members imported.
   */
  private final case class Scope(
      seqPackage: String,
      isScala3: Boolean,
      pkg: String = "",
      types: Map[String, String] = Map.empty,
      wildcardTypes: Map[String, String] = Map.empty,
      wildcards: List[String] = Nil,
  ) {
    def enterPackage(ref: Term): Scope =
      if (pkg.isEmpty) copy(pkg = path(ref))
      // Members of the outer package clause are visible in the inner one.
      else copy(pkg = s"$pkg.${path(ref)}", wildcards = wildcards :+ pkg)

    /** Adds types defined in `stats`, which Java can reference using `prefix`. */
    def define(stats: List[Stat], prefix: String = ""): Scope = {
      val names = stats.collect {
        case t: Defn.Trait => t.name.value
        case c: Defn.Class => c.name.value
        case e: Defn.Enum => e.name.value
      }
      copy(types = types ++ names.map(n => n -> (prefix + n)))
    }

    def withTypeParams(tparams: List[Type.Param]): Scope =
      copy(types = types ++ tparams.map { tparam =>
        // Higher kinded types can't be expressed in Java.
        val isHigherKinded = tparam.tparamClause.values.nonEmpty
        tparam.name.value ->
          (if (isHigherKinded) ObjectType else tparam.name.value)
      })

    def withImport(importer: Importer): Scope = {
      val prefix = path(importer.ref)
      val hidden = importer.importees.collect {
        case Importee.Rename(from, _) => from.value
        case Importee.Unimport(name) => name.value
      }
      importer.importees.foldLeft(this) {
        case (scope, Importee.Name(name)) =>
          scope.withType(name.value, s"$prefix.${name.value}")
        case (scope, Importee.Rename(from, to)) =>
          scope.withType(to.value, s"$prefix.${from.value}")
        case (scope, _: Importee.Wildcard) =>
          // Replaces names from the wildcard imports in outer scopes.
          val shadowed = shadowedTypes(prefix) -- hidden
          scope.copy(
            wildcardTypes =
              scope.wildcardTypes ++ shadowed.map(n => n -> s"$prefix.$n"),
            wildcards = scope.wildcards :+ prefix,
          )
        case (scope, _) => scope
      }
    }

    def lookup(name: String): Option[String] =
      types.get(name).orElse(wildcardTypes.get(name))

    private def withType(name: String, javaName: String): Scope =
      copy(types = types + (name -> javaName))

    /** The dot-separated path of a stable reference, with imports expanded. */
    def path(ref: Term): String = ref match {
      case Term.Select(Term.Name("_root_"), name) => name.value
      case Term.Select(qual, name) => s"${path(qual)}.${name.value}"
      case Term.Name(name) => lookup(name).getOrElse(name)
      case _ => UnknownType
    }
  }

  /** A definition with the names that are in scope for it. */
  private final case class Scoped[+T](tree: T, scope: Scope)

  /** A line of the outline, with the position of the Scala name it's from. */
  private final case class Line(text: String, origin: Option[Position])
  private object Line {
    def apply(text: String, origin: Name): Line = Line(text, Some(origin.pos))
  }

  /** A Java method, with all the types already rendered. */
  private final case class Method(
      name: String,
      tparams: String,
      params: String,
      result: String,
      origin: Name,
      isAbstract: Boolean = false,
      throwsClause: String = "",
  ) {
    def render(modifiers: String, isInterface: Boolean = false): Line = {
      val typeParams = if (tparams.isEmpty) "" else s"$tparams "
      val kind =
        if (isAbstract) " abstract" else if (isInterface) " default" else ""
      val body = if (isAbstract) ";" else " { throw null; }"
      Line(
        s"$modifiers$kind $typeParams$result $name($params)$throwsClause$body",
        origin,
      )
    }
  }

  private final case class JavaClass(
      name: String,
      origin: Name,
      header: String,
      body: List[Line],
  ) {
    def lines: List[Line] =
      Line(s"$header {", origin) ::
        body.map(line => line.copy(text = "  " + line.text)) :::
        List(Line("}", None))
  }

  private object Generator {

    def packageOutlines(stats: List[Stat], outer: Scope): List[JavaOutline] = {
      val scoped = withScopes(stats, outer)
      val nested = scoped.flatMap {
        case Scoped(p: Pkg, scope) =>
          packageOutlines(p.body.stats, scope.enterPackage(p.ref))
        case _ => Nil
      }
      def header(wildcards: List[String]) =
        List(
          Option.when(outer.pkg.nonEmpty)(s"package ${outer.pkg};\n\n"),
          Option.when(wildcards.nonEmpty)(
            wildcards
              .map(wildcard => s"import $wildcard.*;\n")
              .mkString("", "", "\n")
          ),
        ).flatten.mkString
      val classes = classesOf(scoped, isTopLevel = true, isStatic = false)
      nested ++ classes.map { c =>
        // Companions are in the same outline, but can have different imports.
        val name = c.name.stripSuffix("$")
        val imported = scoped.collect {
          case stat @ Scoped(d: Member, _) if d.name.value == name =>
            wildcards(stat)
        }.flatten
        val classHeader = header(imported.distinct)
        val headerLines = classHeader.count(_ == '\n')
        val origins = for {
          (line, index) <- c.lines.zipWithIndex
          origin <- line.origin
        } yield (headerLines + index) -> origin
        JavaOutline(
          outer.pkg,
          c.name,
          c.lines.map(_.text).mkString(classHeader, "\n", "\n"),
          origins.toMap,
        )
      }
    }

    /**
     * Definitions are visible everywhere, but imports only after them.
     *
     * @param prefix see `Scope.define`.
     */
    private def withScopes(
        definitions: List[Stat],
        outer: Scope,
        prefix: String = "",
    ): List[Scoped[Stat]] = {
      val stats = desugarEnums(definitions)
      val scopes = stats.scanLeft(outer.define(stats, prefix)) {
        case (scope, i: Import) =>
          i.importers.foldLeft(scope)(_.withImport(_)).define(stats, prefix)
        case (scope, _) => scope
      }
      stats.zip(scopes).map { case (stat, scope) => Scoped(stat, scope) }
    }

    /**
     * Replaces enums with the definitions that they are compiled to, which are
     * marked with `EnumMod`:
     *  - an abstract class with the members,
     *  - a companion object with the cases. The ones with parameters are case
     *    classes and the other ones are static fields, see `enumFields`.
     */
    private def desugarEnums(stats: List[Stat]): List[Stat] = {
      val cases = stats.collect { case e: Defn.Enum =>
        e.name.value -> enumCases(e)
      }.toMap
      val objects = stats.collect { case o: Defn.Object => o.name.value }.toSet
      stats.flatMap {
        case e: Defn.Enum =>
          val name = e.name.value
          val members = e.templ.body.stats.filterNot(isEnumCase)
          val enumClass = Defn.Class(
            EnumMod :: Mod.Abstract() :: e.mods,
            e.name,
            e.tparamClause,
            e.ctor,
            withStats(e.templ, members),
          )
          val companion = Option.when(!objects.contains(name))(
            Defn.Object(
              e.mods,
              Term.Name(e.name.origin, name),
              Template(None, Nil, Template.Body(None, cases(name)), Nil),
            )
          )
          enumClass :: companion.toList
        case o: Defn.Object if cases.contains(o.name.value) =>
          val stats = o.templ.body.stats ++ cases(o.name.value)
          List(o.copy(templ = withStats(o.templ, stats)))
        case c: Defn.EnumCase if isClassCase(c) =>
          List(
            Defn.Class(
              EnumMod :: Mod.Case() :: c.mods,
              Type.Name(c.name.origin, c.name.value),
              c.tparamClause,
              c.ctor,
              Template(None, c.inits, Template.Body(None, Nil), Nil),
            )
          )
        case stat => List(stat)
      }
    }

    private def withStats(templ: Template, stats: List[Stat]): Template =
      Template(None, templ.inits, Template.Body(None, stats), Nil)

    private def isEnumCase(stat: Stat): Boolean =
      stat.is[Defn.EnumCase] || stat.is[Defn.RepeatedEnumCase]

    private def isClassCase(c: Defn.EnumCase): Boolean =
      c.ctor.paramClauses.nonEmpty

    /** Cases of an enum, with the parent and the type parameters filled in. */
    private def enumCases(e: Defn.Enum): List[Defn.EnumCase] = {
      val tparams = e.tparamClause.values
      def parent(args: List[Type]) = {
        val tpe =
          if (args.isEmpty) Type.Name(e.name.value)
          else Type.Apply(Type.Name(e.name.value), Type.ArgClause(args))
        List(Init(tpe, Name.Anonymous(), Seq.empty[Term.ArgClause]))
      }
      // Type parameters are as specific as possible if there are no parameters.
      val singletonParent = parent(
        tparams.map(tparam =>
          if (tparam.mods.exists(_.is[Mod.Covariant]))
            tparam.bounds.lo.getOrElse(Type.Name("Nothing"))
          else if (tparam.mods.exists(_.is[Mod.Contravariant]))
            tparam.bounds.hi.getOrElse(Type.Name("Any"))
          // Scala doesn't allow it without an explicit parent.
          else Type.Name("Any")
        )
      )
      val tparamNames = tparams.map(_.name.value).toSet
      def usesTypeParams(tree: Tree): Boolean = tree match {
        case Type.Name(name) => tparamNames.contains(name)
        // Only the prefix can be a type parameter
        case Type.Select(_, _) => false
        case Type.Project(qual, _) => usesTypeParams(qual)
        case _ => tree.children.exists(usesTypeParams)
      }
      e.templ.body.stats.flatMap {
        case c: Defn.EnumCase
            if c.inits.nonEmpty && isClassCase(c) &&
              c.tparamClause.values.isEmpty &&
              (c.ctor.paramClauses.flatMap(_.values).flatMap(_.decltpe) ++
                c.inits.map(_.tpe)).exists(usesTypeParams) =>
          List(Defn.EnumCase(c.mods, c.name, e.tparamClause, c.ctor, c.inits))
        case c: Defn.EnumCase if c.inits.nonEmpty => List(c)
        case c: Defn.EnumCase
            if isClassCase(c) && c.tparamClause.values.isEmpty =>
          val inits = parent(tparams.map(t => Type.Name(t.name.value)))
          List(Defn.EnumCase(c.mods, c.name, e.tparamClause, c.ctor, inits))
        case c: Defn.EnumCase =>
          List(
            Defn.EnumCase(
              c.mods,
              c.name,
              c.tparamClause,
              c.ctor,
              singletonParent,
            )
          )
        case c: Defn.RepeatedEnumCase =>
          c.cases.map(name =>
            Defn.EnumCase(
              c.mods,
              name,
              Type.ParamClause(Nil),
              Ctor.Primary(Nil, Name.Anonymous(), Seq.empty[Term.ParamClause]),
              singletonParent,
            )
          )
        case _ => Nil
      }
    }

    /** Enum cases without parameters, which are fields and not methods in Java. */
    private def enumFields(
        companion: Option[Scoped[Defn.Object]]
    ): List[(Name, String)] =
      for {
        Scoped(o, scope) <- companion.toList
        case c: Defn.EnumCase <- o.templ.body.stats
        if !isClassCase(c) && isValidJavaName(c.name.value)
        parent <- c.inits.headOption
      } yield c.name -> javaType(parent.tpe, scope, TypeArgPosition)

    /** Includes nested imports, since Java has them only at the top of a file. */
    private def wildcards(definition: Scoped[Stat]): List[String] = {
      val nested = definition.tree match {
        case c: Defn.Class => c.templ.body.stats
        case t: Defn.Trait => t.templ.body.stats
        case o: Defn.Object => o.templ.body.stats
        case _ => Nil
      }
      definition.scope.wildcards ++
        withScopes(nested, definition.scope).flatMap(wildcards)
    }

    // ---------------------------------------------------------------------
    // Type definitions
    // ---------------------------------------------------------------------

    /**
     * @param isStatic if the classes are nested in a static context, so that
     *                 modules can be defined there.
     */
    private def classesOf(
        stats: List[Scoped[Stat]],
        isTopLevel: Boolean,
        isStatic: Boolean,
    ): List[JavaClass] = {
      val modifiers = if (isStatic) "public static" else "public"
      // Top-level private classes are visible in the whole package.
      def isVisible(name: Name, mods: List[Mod]) =
        isValidJavaTypeName(name.value) && (isTopLevel || !isPrivate(mods))
      val hasModules = isTopLevel || isStatic
      val objects = stats.collect {
        case Scoped(o: Defn.Object, scope) if isVisible(o.name, o.mods) =>
          o.name.value -> Scoped(o, scope)
      }.toMap
      // In Scala 2 only top-level classes get forwarders from their companion.
      val hasForwarders =
        isTopLevel || isStatic && stats.exists(_.scope.isScala3)
      def forwarded(name: String) = objects.get(name).filter(_ => hasForwarders)
      val classNames = stats.collect {
        case Scoped(c: Defn.Class, _) => c.name.value
        case Scoped(t: Defn.Trait, _) => t.name.value
      }.toSet

      stats.flatMap {
        case Scoped(c: Defn.Class, scope) if isVisible(c.name, c.mods) =>
          val name = c.name.value
          val companion = objects.get(name)
          val module = Option.when(
            hasModules && (companion.nonEmpty || isCase(c))
          )(
            moduleClass(
              companion.fold[Name](c.name)(_.tree.name),
              companion,
              Some(Scoped(c, scope)),
              modifiers,
            )
          )
          classClass(c, forwarded(name), scope, hasForwarders, modifiers) ::
            module.toList
        case Scoped(t: Defn.Trait, scope) if isVisible(t.name, t.mods) =>
          val name = t.name.value
          val module = objects
            .get(name)
            .filter(_ => hasModules)
            .map(o => moduleClass(o.tree.name, Some(o), None, modifiers))
          traitClass(t, forwarded(name), scope) :: module.toList
        case Scoped(o: Defn.Object, scope)
            if hasModules && isVisible(o.name, o.mods) &&
              !classNames.contains(o.name.value) =>
          val name = o.name.value
          val module = Some(Scoped(o, scope))
          val mirror = Option.when(isTopLevel)(
            JavaClass(
              name,
              o.name,
              s"public final class $name",
              forwarders(name, module, None, Set.empty) ++
                nestedInModule(Scoped(o, scope)),
            )
          )
          mirror.toList :+ moduleClass(o.name, module, None, modifiers)
        case _ => Nil
      }
    }

    private def classClass(
        c: Defn.Class,
        companion: Option[Scoped[Defn.Object]],
        outer: Scope,
        hasForwarders: Boolean,
        modifiers: String,
    ): JavaClass = {
      val name = c.name.value
      val tparams = c.tparamClause.values
      val classScope = outer.withTypeParams(tparams)
      val scope = classScope.define(c.templ.body.stats)
      val members = withScopes(c.templ.body.stats, classScope)
      val superTypes = parents(c.templ.inits, scope)
      // The compiler marks it as an enum also for javac, for example in `switch`.
      val isJavaEnum = isEnum(c) && !isCase(c) && superTypes.headOption.exists(
        parent => parent.stripPrefix("java.lang.").startsWith("Enum<")
      )
      val syntheticParents =
        if (isCase(c)) List("scala.Product", "java.io.Serializable")
        else if (isEnum(c)) List("scala.reflect.Enum")
        else Nil
      val abstractModifier =
        if (c.mods.exists(_.isInstanceOf[Mod.Abstract])) " abstract" else ""

      val secondary = members.collect {
        case Scoped(ctor: Ctor.Secondary, scope) =>
          (ctor.name, ctor.mods, ctor.paramClauses, scope)
      }
      val constructors =
        for {
          (origin, mods, clauses, scope) <-
            (c.name, c.ctor.mods, c.ctor.paramClauses, scope) :: secondary
          // Only Scala can create instances of an enum or its cases.
          visibility = if (isPrivate(mods) || isEnum(c)) "private" else "public"
        } yield Line(
          s"$visibility $name(${params(clauses.flatMap(_.values).toList, scope)})${throwsClause(mods, scope)} {}",
          origin,
        )
      val methods = accessors(c, scope) ++ members.flatMap(methodsOf) ++
        Option.when(hasSyntheticCopy(c, outer.isScala3))(
          caseClassMethod("copy", c, outer)
        )
      val nested =
        classesOf(
          members,
          isTopLevel = false,
          isStatic = false,
        )
      val static =
        if (hasForwarders)
          forwarders(
            name,
            companion,
            Some(Scoped(c, outer)),
            methods.map(_.name).toSet ++ objectMembers ++
              (if (isCase(c)) productMembers else Nil) ++
              // Every enum in Java already has these methods.
              (if (isJavaEnum) List("values", "valueOf") else Nil),
          ) ++ companion.toList.flatMap(nestedInModule)
        else Nil
      if (isJavaEnum) {
        val constants = enumFields(companion).map((origin, _) =>
          Line(s"${origin.value},", origin)
        )
        JavaClass(
          name,
          c.name,
          s"$modifiers enum $name" +
            list(" implements ", superTypes.drop(1) ++ syntheticParents),
          constants ++ List(Line(";", None)) ++
            methods.map(_.copy(isAbstract = false).render("public")) ++
            nested.flatMap(_.lines) ++ static,
        )
      } else
        JavaClass(
          name,
          c.name,
          s"$modifiers$abstractModifier class $name${typeParams(tparams, scope)}" +
            parentClauses(superTypes, syntheticParents),
          constructors ++ methods.map(_.render("public")) ++
            objectMethods(name, c.name, superTypes, methods) ++
            nested.flatMap(_.lines) ++ static,
        )
    }

    private def traitClass(
        t: Defn.Trait,
        companion: Option[Scoped[Defn.Object]],
        outer: Scope,
    ): JavaClass = {
      val tparams = t.tparamClause.values
      val traitScope = outer.withTypeParams(tparams)
      val scope = traitScope.define(t.templ.body.stats)
      val members = withScopes(t.templ.body.stats, traitScope)
      val interfaces = t.templ.inits
        .map(init => javaType(init.tpe, scope, TypeArgPosition))
        .filterNot(_ == ObjectType)
      val methods = members.flatMap(methodsOf)
      val nested =
        classesOf(
          members,
          isTopLevel = false,
          isStatic = false,
        )
      JavaClass(
        t.name.value,
        t.name,
        s"public interface ${t.name.value}${typeParams(tparams, scope)}" +
          list(" extends ", interfaces),
        methods.map(_.render("public", isInterface = true)) ++
          nested.flatMap(_.lines) ++
          forwarders(
            t.name.value,
            companion,
            None,
            methods.map(_.name).toSet ++ objectMembers,
          ) ++ companion.toList.flatMap(nestedInModule),
      )
    }

    /** The module class `Foo$` of an object `Foo`, with the `MODULE$` instance. */
    private def moduleClass(
        name: Name,
        obj: Option[Scoped[Defn.Object]],
        companion: Option[Scoped[Defn.Class]],
        modifiers: String,
    ): JavaClass = {
      val className = name.value + "$"
      val superTypes =
        obj.toList.flatMap(o => parents(o.tree.templ.inits, o.scope))
      val methods = moduleMethods(name.value, obj, companion)
      val fields = enumFields(obj).map((origin, tpe) =>
        Line(s"public static final $tpe ${origin.value} = null;", origin)
      )
      JavaClass(
        className,
        name,
        s"$modifiers final class $className" +
          parentClauses(superTypes),
        Line(s"public static final $className MODULE$$ = null;", name) ::
          fields :::
          methods.map(_.render("public")) :::
          objectMethods(className, name, superTypes, methods),
      )
    }

    /**
     * Methods of a module, with the ones that are generated by the compiler for
     * companions of case classes and enums.
     */
    private def moduleMethods(
        name: String,
        obj: Option[Scoped[Defn.Object]],
        companion: Option[Scoped[Defn.Class]],
    ): List[Method] = {
      val declared = obj.toList.flatMap { case Scoped(o, outer) =>
        withScopes(o.templ.body.stats, outer, prefix = s"$name.")
          .flatMap(methodsOf)
      }
      val caseClass = companion.filter(c => isCase(c.tree)).toList
      val synthetic = caseClass.map { case Scoped(c, outer) =>
        caseClassMethod("apply", c, outer)
      }
      val enumMethods = for {
        c <- companion.toList
        if isEnum(c.tree) && !isCase(c.tree)
        method <- enumModuleMethods(c.tree, obj)
      } yield method
      enumMethods ++ declared ++ synthetic.filterNot(m =>
        declared.exists(d => d.name == m.name && d.params == m.params)
      )
    }

    private def enumModuleMethods(
        c: Defn.Class,
        companion: Option[Scoped[Defn.Object]],
    ): List[Method] = {
      val tpe =
        c.name.value + list("<", c.tparamClause.values.map(_ => "?"), ">")
      // Can't be listed if there are any cases with parameters.
      val hasClassCases = companion.exists(_.tree.templ.body.stats.exists {
        case c: Defn.EnumCase => isClassCase(c)
        case _ => false
      })
      val listing =
        if (hasClassCases) Nil
        else
          List(
            Method("values", "", "", s"$tpe[]", c.name),
            Method("valueOf", "", "java.lang.String x$1", tpe, c.name),
          )
      listing :+ Method("fromOrdinal", "", "int ordinal", tpe, c.name)
    }

    /** `apply` or `copy`, which have the same parameters as the constructor. */
    private def caseClassMethod(
        name: String,
        c: Defn.Class,
        outer: Scope,
    ): Method = {
      val tparams = c.tparamClause.values
      val scope = outer.withTypeParams(tparams)
      Method(
        name,
        typeParams(tparams, scope),
        params(c.ctor.paramClauses.flatMap(_.values).toList, scope),
        c.name.value + list("<", tparams.map(_.name.value), ">"),
        c.name,
      )
    }

    /**
     * Any other member named `copy` replaces the synthetic one in Scala 2, but
     * in Scala 3 only a method with the same parameters does. An inherited
     * `copy` can't be seen here.
     */
    private def hasSyntheticCopy(c: Defn.Class, isScala3: Boolean): Boolean = {
      def types(params: Iterable[Term.Param]) =
        params.flatMap(_.decltpe).map(_.syntax).toList
      def isCopy(name: Name) = name.value == "copy"
      val ctorParams = c.ctor.paramClauses.flatMap(_.values)
      val ctorTypes = ctorParams.flatMap(_.decltpe)
      val stats = c.templ.body.stats
      val isAllowed =
        if (isScala3)
          !isPrivate(c.ctor.mods) && !stats.exists {
            case d: Defn.Def if isCopy(d.name) =>
              val params = d.paramClauseGroups.flatMap(_.paramClauses)
              types(params.flatMap(_.values)) == types(ctorParams)
            case _ => false
          }
        else
          !ctorTypes.exists(_.is[Type.ByName]) &&
          !ctorParams.exists(param => isCopy(param.name)) && !stats.exists {
            case d: Defn.Def => isCopy(d.name)
            case v: Defn.Val => names(v.pats).exists(isCopy)
            case v: Defn.Var => names(v.pats).exists(isCopy)
            case o: Defn.Object => isCopy(o.name)
            case _ => false
          }
      isCase(c) && isAllowed && !c.mods.exists(_.is[Mod.Abstract]) &&
      !ctorTypes.exists(_.is[Type.Repeated])
    }

    /**
     * Scala doesn't generate a static forwarder if it would clash with an
     * instance member of the companion class. Members inherited from parents
     * other than `Object` and `Product` are not known here.
     */
    private def forwarders(
        name: String,
        obj: Option[Scoped[Defn.Object]],
        companion: Option[Scoped[Defn.Class]],
        instanceMembers: Set[String],
    ): List[Line] =
      moduleMethods(name, obj, companion)
        .filterNot(m => instanceMembers.contains(m.name))
        .map(_.copy(isAbstract = false).render("public static"))

    private def nestedInModule(o: Scoped[Defn.Object]): List[Line] =
      classesOf(
        withScopes(o.tree.templ.body.stats, o.scope),
        isTopLevel = false,
        isStatic = true,
      ).flatMap(_.lines)

    /**
     * The parents of a class, without `Object`.
     *
     * There is no way to tell from the syntax if the first one is a class or a
     * trait, so `parentClauses` emits it in both `extends` and `implements`.
     * Javac reports an error in the outline for the wrong one and ignores it.
     */
    private def parents(inits: List[Init], scope: Scope): List[String] =
      inits
        .map(init => javaType(init.tpe, scope, TypeArgPosition))
        .filterNot(tpe => tpe == ObjectType || tpe == "Object")

    private def parentClauses(
        parents: List[String],
        interfaces: List[String] = Nil,
    ): String =
      parents.headOption.fold("")(first => s" extends $first") +
        list(" implements ", (parents ++ interfaces).distinct)

    /**
     * Methods of `Object`, needed only if there are parents. If the first one is
     * an interface then `extends` is invalid and javac no longer finds the
     * members of `Object`.
     */
    private def objectMethods(
        className: String,
        origin: Name,
        parents: List[String],
        declared: List[Method],
    ): List[Line] =
      if (parents.isEmpty) Nil
      else {
        def firstParamType(m: Method) = m.params.takeWhile(_ != ' ')
        val overridable = List(
          Method("toString", "", "", "java.lang.String", origin),
          Method("hashCode", "", "", "int", origin),
          Method("equals", "", s"$ObjectType obj", "boolean", origin),
        ).filterNot(m =>
          declared.exists(d =>
            d.name == m.name && firstParamType(d) == firstParamType(m)
          )
        )
        val interrupted = "throws java.lang.InterruptedException"
        overridable.map(_.render("public")) ++ List(
          s"public final java.lang.Class<? extends $className> getClass() { throw null; }",
          "public final void notify() {}",
          "public final void notifyAll() {}",
          s"public final void wait() $interrupted {}",
          s"public final void wait(long timeoutMillis) $interrupted {}",
          s"public final void wait(long timeoutMillis, int nanos) $interrupted {}",
        ).map(Line(_, origin))
      }

    // ---------------------------------------------------------------------
    // Members
    // ---------------------------------------------------------------------

    /** Accessors for constructor parameters that are fields. */
    private def accessors(c: Defn.Class, scope: Scope): List[Method] = {
      val clauses = c.ctor.paramClauses.map(_.values).toList
      for {
        (clause, index) <- clauses.zipWithIndex
        param <- clause
        isVar = param.mods.exists(_.is[Mod.VarParam])
        isVal = param.mods.exists(_.is[Mod.ValParam])
        if isVar || isVal || (isCase(c) && index == 0)
        if !isPrivate(param.mods)
        method <- fields(
          List(param.name),
          param.decltpe,
          None,
          isVar,
          isAbstract = false,
          scope,
        )
      } yield method
    }

    private def methodsOf(stat: Scoped[Stat]): List[Method] = {
      val scope = stat.scope
      stat.tree match {
        case d: Defn.Def if !isPrivate(d.mods) =>
          method(
            d.name,
            d.mods,
            d.paramClauseGroups,
            d.decltpe,
            Some(d.body),
            scope,
          )
        case d: Decl.Def if !isPrivate(d.mods) =>
          method(
            d.name,
            d.mods,
            d.paramClauseGroups,
            Some(d.decltpe),
            None,
            scope,
          )
        case v: Defn.Val if !isPrivate(v.mods) =>
          fields(names(v.pats), v.decltpe, Some(v.rhs), false, false, scope)
        case v: Defn.Var if !isPrivate(v.mods) =>
          fields(names(v.pats), v.decltpe, Some(v.body), true, false, scope)
        case v: Decl.Val if !isPrivate(v.mods) =>
          fields(names(v.pats), Some(v.decltpe), None, false, true, scope)
        case v: Decl.Var if !isPrivate(v.mods) =>
          fields(names(v.pats), Some(v.decltpe), None, true, true, scope)
        case _ => Nil
      }
    }

    private def names(pats: List[Pat]): List[Name] =
      pats.collect { case Pat.Var(name) => name }

    private def method(
        name: Name,
        mods: List[Mod],
        groups: List[Member.ParamClauseGroup],
        decltpe: Option[Type],
        body: Option[Term],
        outer: Scope,
    ): List[Method] = {
      val tparams = groups.flatMap(_.tparamClause.values)
      val scope = outer.withTypeParams(tparams)
      validMethod(
        Method(
          NameTransformer.encode(name.value),
          typeParams(tparams, scope),
          params(groups.flatMap(_.paramClauses.flatMap(_.values)), scope),
          resultType(decltpe, body, scope),
          name,
          isAbstract = body.isEmpty,
          throwsClause(mods, scope),
        )
      )
    }

    /** Exceptions from `@throws[E]` and `@throws(classOf[E])` annotations. */
    private def throwsClause(mods: List[Mod], scope: Scope): String = {
      def isThrows(tpe: Type): Boolean = tpe match {
        case Type.Name("throws") => true
        case Type.Select(Term.Name("scala"), Type.Name("throws")) => true
        case _ => false
      }
      val exceptions = mods.collect { case Mod.Annot(init) =>
        init.tpe match {
          case Type.Apply.After_4_6_0(tpe, args) if isThrows(tpe) =>
            args.values
          case tpe if isThrows(tpe) =>
            init.argClauses.toList
              .flatMap(_.values)
              .collect {
                case Term.ApplyType.After_4_6_0(Term.Name("classOf"), args) =>
                  args.values
              }
              .flatten
          case _ => Nil
        }
      }.flatten
      list(
        " throws ",
        exceptions.map(javaType(_, scope, TypeArgPosition)).distinct,
      )
    }

    private def fields(
        names: List[Name],
        decltpe: Option[Type],
        body: Option[Term],
        isVar: Boolean,
        isAbstract: Boolean,
        scope: Scope,
    ): List[Method] = {
      val tpe = resultType(decltpe, body, scope)
      val paramType = if (tpe == "void") "scala.runtime.BoxedUnit" else tpe
      names.flatMap { origin =>
        val name = NameTransformer.encode(origin.value)
        val getter = Method(name, "", "", tpe, origin, isAbstract)
        val setter = Option.when(isVar)(
          Method(
            s"${name}_$$eq",
            "",
            s"$paramType x$$1",
            "void",
            origin,
            isAbstract,
          )
        )
        (getter :: setter.toList).flatMap(validMethod)
      }
    }

    private def validMethod(method: Method): List[Method] =
      if (isValidJavaName(method.name)) List(method) else Nil

    private def params(params: List[Term.Param], scope: Scope): String =
      params.zipWithIndex
        .map { case (param, i) =>
          val tpe =
            param.decltpe.fold(UnknownType)(javaType(_, scope, ValuePosition))
          val name = NameTransformer.encode(param.name.value)
          val isUnique = params.count(_.name.value == param.name.value) == 1
          if (isUnique && isValidJavaName(name)) s"$tpe $name"
          else s"$tpe x$$${i + 1}"
        }
        .mkString(", ")

    private def typeParams(tparams: List[Type.Param], scope: Scope): String =
      list(
        "<",
        tparams.map { tparam =>
          val upper = tparam.bounds.hi
            .map(javaType(_, scope, TypeArgPosition))
            .filterNot(_ == ObjectType)
          tparam.name.value + upper.fold("")(hi => s" extends $hi")
        },
        ">",
      )

    private def list(
        start: String,
        elems: List[String],
        end: String = "",
    ): String =
      if (elems.isEmpty) "" else elems.mkString(start, ", ", end)

    // ---------------------------------------------------------------------
    // Types
    // ---------------------------------------------------------------------

    private def javaType(
        tpe: Type,
        scope: Scope,
        position: TypePosition,
    ): String = {
      def typeArg(t: Type): String = javaType(t, scope, TypeArgPosition)
      def applied(base: String, args: List[Type]): String =
        if (base == ObjectType) ObjectType
        else base + list("<", args.map(typeArg), ">")
      def function(params: List[Type], res: Type): String =
        if (params.size > 22) ObjectType
        else applied(s"scala.Function${params.size}", params :+ res)
      def isArray(t: Type): Boolean = t match {
        case Type.Name("Array") => true
        case Type.Select(qual, Type.Name("Array")) =>
          scope.path(qual) == "scala"
        case _ => false
      }

      tpe match {
        case Type.Name(name) => typeName(name, scope, position)
        case Type.Select(qual, Type.Name(name)) =>
          val prefix = scope.path(qual)
          Option
            .when(prefix == "scala")(builtinType(name, scope, position))
            .flatten
            .getOrElse(s"$prefix.$name")
        case Type.Project(qual, name) => s"${typeArg(qual)}.${name.value}"
        case Type.Apply.After_4_6_0(t, args) if isArray(t) =>
          args.values
            .map(javaType(_, scope, ValuePosition) + "[]")
            .headOption
            .getOrElse(ObjectType)
        case Type.Apply.After_4_6_0(t, args) =>
          applied(typeArg(t), args.values)
        case Type.Function.After_4_6_0(params, res) =>
          function(params.values, res)
        case Type.ContextFunction.After_4_6_0(params, res) =>
          function(params.values, res)
        case Type.Tuple(args) if args.size <= 22 =>
          applied(s"scala.Tuple${args.size}", args)
        case Type.ByName(t) => applied("scala.Function0", List(t))
        case Type.Repeated(t) => applied(s"${scope.seqPackage}.Seq", List(t))
        case Type.Annotate(t, _) => javaType(t, scope, position)
        case Type.With(lhs, _) => javaType(lhs, scope, position)
        case Type.Refine.After_4_9_9(Some(t), _) => javaType(t, scope, position)
        case Type.Existential.After_4_9_9(t, _) => javaType(t, scope, position)
        case _: Type.Wildcard | _: Type.AnonymousParam
            if position == TypeArgPosition =>
          "?"
        case _ => UnknownType
      }
    }

    private def typeName(
        name: String,
        scope: Scope,
        position: TypePosition,
    ): String =
      scope
        .lookup(name)
        .orElse(builtinType(name, scope, position))
        .getOrElse(name)

    /** Types that can be used without an import or qualified with `scala`. */
    private def builtinType(
        name: String,
        scope: Scope,
        position: TypePosition,
    ): Option[String] =
      name match {
        case "Unit" if position == ReturnPosition => Some("void")
        case "Unit" => Some("scala.runtime.BoxedUnit")
        case "Seq" | "IndexedSeq" => Some(s"${scope.seqPackage}.$name")
        case _ if position == TypeArgPosition && primitives.contains(name) =>
          Some(ObjectType)
        case _ => primitives.get(name).orElse(scalaDefaultTypes.get(name))
      }

    private def resultType(
        decltpe: Option[Type],
        body: Option[Term],
        scope: Scope,
    ): String =
      decltpe
        .map(javaType(_, scope, ReturnPosition))
        .orElse(body.map(inferType(_, scope)))
        .getOrElse(UnknownType)

    /** Best-effort inference for definitions without an explicit type. */
    private def inferType(body: Term, scope: Scope): String = body match {
      case _: Lit.Int => "int"
      case _: Lit.Long => "long"
      case _: Lit.Double => "double"
      case _: Lit.Float => "float"
      case _: Lit.Boolean => "boolean"
      case _: Lit.Char => "char"
      case _: Lit.String => "java.lang.String"
      case _: Lit.Unit => "void"
      case Term.Interpolate(Term.Name("s" | "f" | "raw"), _, _) =>
        "java.lang.String"
      case Term.New(init) => javaType(init.tpe, scope, ReturnPosition)
      case Term.Block(stats) =>
        stats.lastOption match {
          case Some(t: Term) => inferType(t, scope)
          case _ => "void"
        }
      case _ => UnknownType
    }
  }
}

/**
 * Helper for creating virtual URIs for Java outlines generated from Scala
 * files.
 *
 * URIs have the format: `file:///path/to/File.scala.metals-scala-java/ClassName.java`
 */
object ScalaJavaVirtualFile {
  private val PathMarker = ".metals-scala-java/"

  def makeUri(scalaFile: AbsolutePath, className: String): URI =
    URI.create(s"${scalaFile.toURI}$PathMarker$className.java")

  def isScalaJavaUri(uri: String): Boolean = uri.contains(PathMarker)

  def extractScalaPath(uri: String): Option[AbsolutePath] =
    uri.indexOf(PathMarker) match {
      case -1 => None
      case index =>
        Try(AbsolutePath.fromAbsoluteUri(URI.create(uri.take(index)))).toOption
    }
}
