package scala.meta.internal.metals

import scala.meta.internal.metals.Synthetics.ForeachResult.Continue
import scala.meta.internal.metals.Synthetics.ForeachResult.Stop
import scala.meta.internal.semanticdb.Synthetic

/**
 * Utilities to work with SemanticDB synthetics.
 */
object Synthetics {
  def existsSymbol(synthetic: Synthetic)(fn: String => Boolean): Boolean = {
    foreachSymbol(synthetic) { symbol =>
      if (fn(symbol)) Stop
      else Continue
    }.isStop
  }

  enum ForeachResult {
    case Continue, Stop

    def isStop: Boolean = this == Stop
  }

  def foreachSymbol(
      synthetic: Synthetic
  )(fn: String => ForeachResult): ForeachResult = {
    import scala.meta.internal.semanticdb.*
    def isStop(t: Tree): Boolean =
      t match {
        case ApplyTree(function, arguments, _) =>
          isStop(function) || arguments.exists(isStop)
        case SelectTree(_, id) =>
          id.exists(isStop)
        case IdTree(symbol) =>
          fn(symbol).isStop
        case TypeApplyTree(function, _) =>
          isStop(function)
        case FunctionTree(_, body) =>
          isStop(body)
        case LiteralTree(_) =>
          false
        case MacroExpansionTree(_, _) =>
          false
        case OriginalTree(_) => false
        case AnnotationTree(_, _) => false
        case AssignTree(_, _) => false
        case Tree.Empty => false
      }
    if (isStop(synthetic.tree)) Stop
    else Continue
  }
}
