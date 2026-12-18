package scala.meta.internal.kpc

import scala.jdk.CollectionConverters._

import scala.meta.internal.pc.DefinitionResultImpl
import scala.meta.pc.DefinitionResult
import scala.meta.pc.OffsetParams
import scala.meta.pc.SymbolSearch

import com.intellij.psi.PsiNameIdentifierOwner
import org.eclipse.lsp4j
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.symbols.KaCallableSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaClassLikeSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaConstructorSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaFunctionSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaSymbol
import org.jetbrains.kotlin.analysis.api.types.KaClassType
import org.jetbrains.kotlin.idea.references.ReferenceUtilsKt
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.psi.KtFile

/** Definition and type definition of the symbol at an offset. */
private[kpc] final class KotlinDefinitionProvider(search: SymbolSearch) {

  def definition(
      file: KtFile,
      snapshot: KotlinCompilerSession#Snapshot,
      params: OffsetParams
  ): DefinitionResult =
    Kt.analyze(file) { s =>
      KtPsi
        .referenceAt(file, params.offset())
        .flatMap(ref =>
          Option(s.resolveToSymbol(ReferenceUtilsKt.getMainReference(ref)))
        )
        .fold(DefinitionResultImpl.empty)(
          definitionOf(s, _, snapshot, params)
        )
    }

  def typeDefinition(
      file: KtFile,
      snapshot: KotlinCompilerSession#Snapshot,
      params: OffsetParams
  ): DefinitionResult =
    Kt.analyze(file) { s =>
      val fromReference =
        KtPsi
          .referenceAt(file, params.offset())
          .flatMap(ref => Option(s.getExpressionType(ref)))
      def fromDeclaration =
        KtPsi
          .declarationAt(file, params.offset())
          .flatMap(decl =>
            Option(s.getSymbol(decl)).collect { case c: KaCallableSymbol =>
              c.getReturnType
            }
          )
      fromReference
        .orElse(fromDeclaration)
        .collect { case tpe: KaClassType => tpe.getSymbol }
        .fold(DefinitionResultImpl.empty)(
          definitionOf(s, _, snapshot, params)
        )
    }

  private def definitionOf(
      s: KaSession,
      symbol: KaSymbol,
      snapshot: KotlinCompilerSession#Snapshot,
      params: OffsetParams
  ): DefinitionResult = {
    val sourceLocation = for {
      psi <- Option(symbol.getPsi)
      target <- Option(psi.getContainingFile)
      path <- snapshot.pathOf(target)
    } yield {
      val name = psi match {
        case owner: PsiNameIdentifierOwner =>
          Option(owner.getNameIdentifier).getOrElse(psi)
        case _ => psi
      }
      new lsp4j.Location(
        path.toUri.toString,
        KtPsi.range(target.getText, name.getTextRange)
      )
    }
    val semanticdb = semanticdbSymbol(symbol).getOrElse("")
    // A library symbol has no source here; Metals finds it in the source
    // jar index. The classpath index finds a class file by the owner of the
    // symbol, so a top-level function also needs its JVM facade symbol.
    val locations = sourceLocation.toList match {
      case Nil if semanticdb.nonEmpty =>
        (semanticdb :: facadeSymbol(s, symbol).toList).iterator
          .map(sym => search.definition(sym, params.uri()).asScala.toList)
          .find(_.nonEmpty)
          .getOrElse(Nil)
      case found => found
    }
    DefinitionResultImpl(semanticdb, locations.asJava)
  }

  /** The symbol in the format of `KotlinMtags` and `semanticdb-kotlinc`. */
  private def semanticdbSymbol(symbol: KaSymbol): Option[String] =
    symbol match {
      case c: KaConstructorSymbol =>
        Option(c.getContainingClassId).map(id =>
          classSymbol(id) + "`<init>`()."
        )
      case c: KaClassLikeSymbol =>
        Option(c.getClassId).map(classSymbol)
      case c: KaCallableSymbol =>
        Option(c.getCallableId).map { id =>
          val owner = Option(id.getClassId)
            .map(classSymbol)
            .getOrElse(packageSymbol(id.getPackageName))
          val suffix = if (c.isInstanceOf[KaFunctionSymbol]) "()." else "."
          owner + encode(id.getCallableName.asString) + suffix
        }
      case _ => None
    }

  /** `pkg/ClientKt#f().` for a top-level `f` in `Client.kt`. */
  private def facadeSymbol(s: KaSession, symbol: KaSymbol): Option[String] =
    symbol match {
      case c: KaCallableSymbol
          if Option(c.getCallableId).exists(_.getClassId == null) =>
        for {
          facade <- Option(s.getContainingJvmClassName(c))
          member <- semanticdbSymbol(c)
        } yield {
          val owner = facade.split('.').map(encode)
          owner.init.map(_ + "/").mkString + owner.last + "#" +
            member.substring(member.lastIndexOf('/') + 1)
        }
      case _ => None
    }

  private def packageSymbol(pkg: FqName): String =
    if (pkg.isRoot) "_empty_/"
    else pkg.pathSegments().asScala.map(n => encode(n.asString) + "/").mkString

  private def classSymbol(id: ClassId): String =
    packageSymbol(id.getPackageFqName) +
      id.getRelativeClassName
        .pathSegments()
        .asScala
        .map(n => encode(n.asString) + "#")
        .mkString

  private def encode(name: String): String =
    if (
      name.nonEmpty && Character.isJavaIdentifierStart(name.head) &&
      name.forall(Character.isJavaIdentifierPart)
    ) name
    else s"`$name`"
}
