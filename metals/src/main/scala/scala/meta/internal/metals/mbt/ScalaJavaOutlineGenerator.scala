package scala.meta.internal.metals.mbt

import java.net.URI

import scala.reflect.NameTransformer
import scala.util.Try
import scala.util.control.NonFatal

import scala.meta.*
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
 *    accessors.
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
   */
  final case class JavaOutline(
      packageName: String,
      className: String,
      text: String,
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
  def generate(path: String, text: String): Option[List[JavaOutline]] =
    try {
      parse(path, text).map(source =>
        Generator.packageOutlines(source.stats, Scope())
      )
    } catch {
      case NonFatal(e) =>
        scribe.debug(s"Failed to generate Java outline for $path", e)
        None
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
    "var", "record", "yield", "sealed", "permits",
  )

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
    "Seq" -> "scala.collection.Seq",
    "IndexedSeq" -> "scala.collection.IndexedSeq",
    "List" -> "scala.collection.immutable.List",
    "Vector" -> "scala.collection.immutable.Vector",
    "Map" -> "scala.collection.immutable.Map",
    "Set" -> "scala.collection.immutable.Set",
    "Range" -> "scala.collection.immutable.Range",
    "StringBuilder" -> "scala.collection.mutable.StringBuilder",
  )

  private val ObjectType = "java.lang.Object"
  // Intentionally doesn't resolve, see the comment at the top.
  private val UnknownType = "UnknownScalaType"

  private def isValidJavaName(name: String): Boolean =
    !javaKeywords.contains(name) && name.nonEmpty &&
      Character.isJavaIdentifierStart(name.head) &&
      name.forall(Character.isJavaIdentifierPart)

  private def isPrivate(mods: List[Mod]): Boolean =
    mods.exists {
      case Mod.Private(_: Name.Anonymous | _: Term.This) => true
      case _ => false
    }

  private def isCase(c: Defn.Class): Boolean =
    c.mods.exists(_.is[Mod.Case])

  /** Where a type is used, which affects how primitives and `Unit` are emitted. */
  private sealed trait TypePosition
  private case object ValuePosition extends TypePosition
  private case object ReturnPosition extends TypePosition
  private case object TypeArgPosition extends TypePosition

  /**
   * Names in scope for the current definition.
   *
   * @param types maps a simple type name to how it should be written in Java.
   * @param wildcards packages with all their members imported.
   */
  private final case class Scope(
      pkg: String = "",
      types: Map[String, String] = Map.empty,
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
      importer.importees.foldLeft(this) {
        case (scope, Importee.Name(name)) =>
          scope.withType(name.value, s"$prefix.${name.value}")
        case (scope, Importee.Rename(from, to)) =>
          scope.withType(to.value, s"$prefix.${from.value}")
        case (scope, _: Importee.Wildcard) =>
          scope.copy(wildcards = scope.wildcards :+ prefix)
        case (scope, _) => scope
      }
    }

    private def withType(name: String, javaName: String): Scope =
      copy(types = types + (name -> javaName))

    /** The dot-separated path of a stable reference, with imports expanded. */
    def path(ref: Term): String = ref match {
      case Term.Select(Term.Name("_root_"), name) => name.value
      case Term.Select(qual, name) => s"${path(qual)}.${name.value}"
      case Term.Name(name) => types.getOrElse(name, name)
      case _ => UnknownType
    }
  }

  /** A Java method, with all the types already rendered. */
  private final case class Method(
      name: String,
      tparams: String,
      params: String,
      result: String,
      isAbstract: Boolean = false,
  ) {
    def render(modifiers: String, isInterface: Boolean = false): String = {
      val typeParams = if (tparams.isEmpty) "" else s"$tparams "
      val kind =
        if (isAbstract) " abstract" else if (isInterface) " default" else ""
      val body = if (isAbstract) ";" else " { throw null; }"
      s"$modifiers$kind $typeParams$result $name($params)$body"
    }
  }

  private final case class JavaClass(
      name: String,
      header: String,
      body: List[String],
  ) {
    def lines: List[String] =
      s"$header {" :: body.map("  " + _) ::: List("}")
  }

  private object Generator {

    def packageOutlines(stats: List[Stat], outer: Scope): List[JavaOutline] = {
      val importers =
        stats.collect { case i: Import => i.importers }.flatten
      val scope = importers.foldLeft(outer)(_.withImport(_)).define(stats)
      val nested = stats
        .collect { case p: Pkg => p }
        .flatMap(p => packageOutlines(p.body.stats, scope.enterPackage(p.ref)))
      val header =
        List(
          Option.when(scope.pkg.nonEmpty)(s"package ${scope.pkg};\n\n"),
          Option.when(scope.wildcards.nonEmpty)(
            scope.wildcards.distinct
              .map(wildcard => s"import $wildcard.*;\n")
              .mkString("", "", "\n")
          ),
        ).flatten.mkString
      val classes = classesOf(stats, scope, isTopLevel = true, isStatic = false)
      nested ++ classes.map(c =>
        JavaOutline(scope.pkg, c.name, c.lines.mkString(header, "\n", "\n"))
      )
    }

    // ---------------------------------------------------------------------
    // Type definitions
    // ---------------------------------------------------------------------

    /**
     * @param isStatic if the classes are nested in a static context, so that
     *                 modules can be defined there.
     */
    private def classesOf(
        stats: List[Stat],
        scope: Scope,
        isTopLevel: Boolean,
        isStatic: Boolean,
    ): List[JavaClass] = {
      val modifiers = if (isStatic) "public static" else "public"
      // Top-level private classes are visible in the whole package.
      def isVisible(name: Name, mods: List[Mod]) =
        isValidJavaName(name.value) && (isTopLevel || !isPrivate(mods))
      val hasModules = isTopLevel || isStatic
      val objects = stats.collect {
        case o: Defn.Object if isVisible(o.name, o.mods) => o.name.value -> o
      }.toMap
      // Only top-level classes get static forwarders from their companion.
      def forwarded(name: String) = objects.get(name).filter(_ => isTopLevel)
      val classNames = stats.collect {
        case c: Defn.Class => c.name.value
        case t: Defn.Trait => t.name.value
      }.toSet

      stats.flatMap {
        case c: Defn.Class if isVisible(c.name, c.mods) =>
          val name = c.name.value
          val companion = objects.get(name)
          val module = Option.when(
            hasModules && (companion.nonEmpty || isCase(c))
          )(moduleClass(name, companion, Some(c), scope, modifiers))
          classClass(c, forwarded(name), scope, isTopLevel, modifiers) ::
            module.toList
        case t: Defn.Trait if isVisible(t.name, t.mods) =>
          val name = t.name.value
          val module = objects
            .get(name)
            .filter(_ => hasModules)
            .map(o => moduleClass(name, Some(o), None, scope, modifiers))
          traitClass(t, forwarded(name), scope) :: module.toList
        case o: Defn.Object
            if hasModules && isVisible(o.name, o.mods) &&
              !classNames.contains(o.name.value) =>
          val name = o.name.value
          val mirror = Option.when(isTopLevel)(
            JavaClass(
              name,
              s"public final class $name",
              forwarders(name, Some(o), None, scope, Set.empty) ++
                nestedInModule(o, scope),
            )
          )
          mirror.toList :+ moduleClass(name, Some(o), None, scope, modifiers)
        case _ => Nil
      }
    }

    private def classClass(
        c: Defn.Class,
        companion: Option[Defn.Object],
        outer: Scope,
        isTopLevel: Boolean,
        modifiers: String,
    ): JavaClass = {
      val name = c.name.value
      val tparams = c.tparamClause.values
      val scope = outer.withTypeParams(tparams).define(c.templ.body.stats)
      val superTypes = parents(c.templ.inits, scope)
      val caseClassParents =
        if (isCase(c)) List("scala.Product", "java.io.Serializable") else Nil
      val abstractModifier =
        if (c.mods.exists(_.isInstanceOf[Mod.Abstract])) " abstract" else ""

      val secondary = c.templ.body.stats.collect { case ctor: Ctor.Secondary =>
        ctor.mods -> ctor.paramClauses
      }
      val constructors =
        for {
          (mods, clauses) <- (c.ctor.mods, c.ctor.paramClauses) :: secondary
          visibility = if (isPrivate(mods)) "private" else "public"
        } yield s"$visibility $name(${params(clauses.flatMap(_.values).toList, scope)}) {}"
      val methods = accessors(c, scope) ++ c.templ.body.stats.flatMap(
        methodsOf(_, scope)
      )
      val nested =
        classesOf(
          c.templ.body.stats,
          scope,
          isTopLevel = false,
          isStatic = false,
        )
      val static =
        if (isTopLevel)
          forwarders(
            name,
            companion,
            Some(c),
            outer,
            methods.map(_.name).toSet,
          ) ++ companion.toList.flatMap(nestedInModule(_, outer))
        else Nil
      JavaClass(
        name,
        s"$modifiers$abstractModifier class $name${typeParams(tparams, scope)}" +
          parentClauses(superTypes, caseClassParents),
        constructors ++ methods.map(_.render("public")) ++
          objectMethods(name, superTypes, methods) ++
          nested.flatMap(_.lines) ++ static,
      )
    }

    private def traitClass(
        t: Defn.Trait,
        companion: Option[Defn.Object],
        outer: Scope,
    ): JavaClass = {
      val tparams = t.tparamClause.values
      val scope = outer.withTypeParams(tparams).define(t.templ.body.stats)
      val interfaces = t.templ.inits
        .map(init => javaType(init.tpe, scope, TypeArgPosition))
        .filterNot(_ == ObjectType)
      val methods = t.templ.body.stats.flatMap(methodsOf(_, scope))
      val nested =
        classesOf(
          t.templ.body.stats,
          scope,
          isTopLevel = false,
          isStatic = false,
        )
      JavaClass(
        t.name.value,
        s"public interface ${t.name.value}${typeParams(tparams, scope)}" +
          list(" extends ", interfaces),
        methods.map(_.render("public", isInterface = true)) ++
          nested.flatMap(_.lines) ++
          companion.toList.flatMap(nestedInModule(_, outer)),
      )
    }

    /** The module class `Foo$` of an object `Foo`, with the `MODULE$` instance. */
    private def moduleClass(
        name: String,
        obj: Option[Defn.Object],
        companion: Option[Defn.Class],
        outer: Scope,
        modifiers: String,
    ): JavaClass = {
      val className = name + "$"
      val superTypes = parents(obj.toList.flatMap(_.templ.inits), outer)
      val methods = moduleMethods(name, obj, companion, outer)
      JavaClass(
        className,
        s"$modifiers final class $className" +
          parentClauses(superTypes),
        s"public static final $className MODULE$$ = null;" ::
          methods.map(_.render("public")) :::
          objectMethods(className, superTypes, methods),
      )
    }

    /** Methods of a module, with `apply` if it's a companion of a case class. */
    private def moduleMethods(
        name: String,
        obj: Option[Defn.Object],
        companion: Option[Defn.Class],
        outer: Scope,
    ): List[Method] = {
      val stats = obj.toList.flatMap(_.templ.body.stats)
      val scope = outer.define(stats, prefix = s"$name.")
      val declared = stats.flatMap(methodsOf(_, scope))
      val synthetic = companion.filter(isCase).toList.map { c =>
        val tparams = c.tparamClause.values
        val classScope = outer.withTypeParams(tparams)
        Method(
          "apply",
          typeParams(tparams, classScope),
          params(c.ctor.paramClauses.flatMap(_.values).toList, classScope),
          name + list("<", tparams.map(_.name.value), ">"),
        )
      }
      declared ++ synthetic.filterNot(m =>
        declared.exists(d => d.name == m.name && d.params == m.params)
      )
    }

    /**
     * Scala doesn't generate a static forwarder if it would clash with an
     * instance member of the companion class.
     */
    private def forwarders(
        name: String,
        obj: Option[Defn.Object],
        companion: Option[Defn.Class],
        outer: Scope,
        instanceMembers: Set[String],
    ): List[String] =
      moduleMethods(name, obj, companion, outer)
        .filterNot(m => instanceMembers.contains(m.name))
        .map(_.copy(isAbstract = false).render("public static"))

    private def nestedInModule(o: Defn.Object, outer: Scope): List[String] =
      classesOf(
        o.templ.body.stats,
        outer.define(o.templ.body.stats),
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
        parents: List[String],
        declared: List[Method],
    ): List[String] =
      if (parents.isEmpty) Nil
      else {
        def firstParamType(m: Method) = m.params.takeWhile(_ != ' ')
        val overridable = List(
          Method("toString", "", "", "java.lang.String"),
          Method("hashCode", "", "", "int"),
          Method("equals", "", s"$ObjectType obj", "boolean"),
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
        )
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
          List(param.name.value),
          param.decltpe,
          None,
          isVar,
          isAbstract = false,
          scope,
        )
      } yield method
    }

    private def methodsOf(stat: Stat, scope: Scope): List[Method] =
      stat match {
        case d: Defn.Def if !isPrivate(d.mods) =>
          method(
            d.name.value,
            d.paramClauseGroups,
            d.decltpe,
            Some(d.body),
            scope,
          )
        case d: Decl.Def if !isPrivate(d.mods) =>
          method(
            d.name.value,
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

    private def names(pats: List[Pat]): List[String] =
      pats.collect { case Pat.Var(name) => name.value }

    private def method(
        name: String,
        groups: List[Member.ParamClauseGroup],
        decltpe: Option[Type],
        body: Option[Term],
        outer: Scope,
    ): List[Method] = {
      val tparams = groups.flatMap(_.tparamClause.values)
      val scope = outer.withTypeParams(tparams)
      validMethod(
        Method(
          NameTransformer.encode(name),
          typeParams(tparams, scope),
          params(groups.flatMap(_.paramClauses.flatMap(_.values)), scope),
          resultType(decltpe, body, scope),
          isAbstract = body.isEmpty,
        )
      )
    }

    private def fields(
        names: List[String],
        decltpe: Option[Type],
        body: Option[Term],
        isVar: Boolean,
        isAbstract: Boolean,
        scope: Scope,
    ): List[Method] = {
      val tpe = resultType(decltpe, body, scope)
      val paramType = if (tpe == "void") "scala.runtime.BoxedUnit" else tpe
      names.map(NameTransformer.encode).flatMap { name =>
        val getter = Method(name, "", "", tpe, isAbstract)
        val setter = Option.when(isVar)(
          Method(s"${name}_$$eq", "", s"$paramType x$$1", "void", isAbstract)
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

      tpe match {
        case Type.Name(name) => typeName(name, scope, position)
        case Type.Select(qual, name) => s"${scope.path(qual)}.${name.value}"
        case Type.Project(qual, name) => s"${typeArg(qual)}.${name.value}"
        case Type.Apply.After_4_6_0(Type.Name("Array"), args) =>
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
        case Type.Repeated(t) => applied("scala.collection.Seq", List(t))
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
      scope.types.getOrElse(
        name,
        name match {
          case "Unit" if position == ReturnPosition => "void"
          case "Unit" => "scala.runtime.BoxedUnit"
          case _ if primitives.contains(name) =>
            if (position == TypeArgPosition) ObjectType else primitives(name)
          case _ => scalaDefaultTypes.getOrElse(name, name)
        },
      )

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
