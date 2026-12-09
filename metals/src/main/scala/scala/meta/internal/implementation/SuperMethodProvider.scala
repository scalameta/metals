package scala.meta.internal.implementation

import scala.annotation.tailrec
import scala.collection.mutable

import scala.meta.internal.semanticdb.ClassSignature
import scala.meta.internal.semanticdb.Scala.*
import scala.meta.internal.semanticdb.SymbolInformation
import scala.meta.internal.semanticdb.TypeRef

final class SuperMethodProvider(
    isJava: Boolean,
    findSymbol: String => Option[SymbolInformation],
) {
  import SuperMethodProvider.*

  private lazy val parentCache = mutable.Map.empty[String, Option[Seq[String]]]

  def findSuperForMethodOrField(
      methodSymbolInformation: SymbolInformation
  ): Option[String] = {
    val overridden = methodSymbolInformation.overriddenSymbols
    if (
      !isJava ||
      methodSymbolInformation.kind != SymbolInformation.Kind.METHOD ||
      overridden.sizeCompare(1) <= 0
    ) {
      overridden.find(isNonStopSymbol)
    } else {
      val candidates = getSuperMethodHierarchy(overridden)
      val owner = methodSymbolInformation.symbol.owner
      candidates match {
        case _ :: _ :: _ if owner.nonEmpty =>
          val byOwner = candidates.groupBy(_.owner)
          nearestOverride(Seq(owner), Set.empty, byOwner)
            .orElse(candidates.headOption)
        case _ => candidates.headOption
      }
    }
  }

  @tailrec
  private def nearestOverride(
      level: Seq[String],
      visited: Set[String],
      candidates: Map[String, List[String]],
  ): Option[String] = {
    val frontier = level.distinct.filterNot(visited)
    frontier.collectFirst(Function.unlift(candidates.get)) match {
      case Some(methods) => methods.headOption
      case None if frontier.isEmpty => None
      case None =>
        val parents =
          frontier.filterNot(_ == "java/lang/Object#").map(parentsOf)
        if (parents.exists(_.isEmpty)) None
        else
          nearestOverride(
            parents.flatten.flatten,
            visited ++ frontier,
            candidates,
          )
    }
  }

  private def parentsOf(symbol: String): Option[Seq[String]] =
    parentCache.getOrElseUpdate(
      symbol,
      findSymbol(symbol).flatMap { info =>
        info.signature match {
          case signature: ClassSignature =>
            val parents = signature.parents.collect {
              case parent: TypeRef
                  if parent.symbol.nonEmpty &&
                    parent.symbol != "unresolved_type#" =>
                parent.symbol
            }
            Option.when(parents.size == signature.parents.size)(parents)
          case _ => None
        }
      },
    )
}

object SuperMethodProvider {
  def getSuperMethodHierarchy(
      overriddenSymbols: Seq[String]
  ): List[String] = {
    overriddenSymbols.filter { sym =>
      isNonStopSymbol(sym)
    }.toList
  }

  private def isNonStopSymbol(symbol: String): Boolean =
    !stopSymbols.exists(stop => symbol.startsWith(stop))

  private final val stopSymbols: Set[String] = Set(
    "scala/AnyRef#", "scala/Serializable#", "java/io/Serializable#",
    "java/lang/Object#", "scala/AnyVal#", "scala/Any#",
  )
}
