package scala.meta.internal.implementation

import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.util.Success

import scala.meta.internal.implementation.Supermethods.formatMethodSymbolForQuickPick
import scala.meta.internal.metals.Compilers
import scala.meta.internal.metals.DefinitionProvider
import scala.meta.internal.metals.MetalsEnrichments.*
import scala.meta.internal.metals.ReportContext
import scala.meta.internal.metals.clients.language.MetalsLanguageClient
import scala.meta.internal.metals.clients.language.MetalsQuickPickItem
import scala.meta.internal.metals.clients.language.MetalsQuickPickParams
import scala.meta.internal.metals.config.UserConfiguration
import scala.meta.internal.metals.mbt.MbtWorkspaceSymbolProvider
import scala.meta.internal.metals.mbt.ProtoJavaSymbolMapper
import scala.meta.internal.mtags.Symbol
import scala.meta.internal.search.SymbolHierarchyOps
import scala.meta.internal.semanticdb.ClassSignature
import scala.meta.internal.semanticdb.Scala.*
import scala.meta.internal.semanticdb.SymbolInformation
import scala.meta.internal.semanticdb.TextDocument
import scala.meta.internal.semanticdb.TypeRef
import scala.meta.io.AbsolutePath

import org.eclipse.lsp4j.Location
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.eclipse.lsp4j.TextDocumentPositionParams

class Supermethods(
    client: MetalsLanguageClient,
    definitionProvider: DefinitionProvider,
    symbolHierarchyOps: SymbolHierarchyOps,
    mbt: MbtWorkspaceSymbolProvider,
    userConfig: () => UserConfiguration,
    compilers: Compilers,
)(using
    ExecutionContext,
    ReportContext,
) {
  private def superMethodFallbacks: List[SuperMethodFallback] =
    if (userConfig().protobufLspEnabled) List(new ProtoSuperMethodFallback(mbt))
    else Nil

  def jumpToSuperMethod(
      commandParams: TextDocumentPositionParams
  ): Future[Unit] = {
    val location = getGoToSuperMethodLocation(commandParams)
    location
      .map { loc =>
        scribe.debug(s"Executing GoToSuperMethod ${loc}")
        client.showLocation(loc.getUri(), loc.getRange()).map(_ => ())
      }
      .getOrElse(Future.unit)
  }

  def jumpToSelectedSuperMethod(
      commandParams: TextDocumentPositionParams
  ): Future[Unit] = {
    def execute(
        methodSymbols: List[String],
        path: AbsolutePath,
    ): Future[Unit] = {
      askUserToSelectSuperMethod(methodSymbols)
        .flatMap(
          _.flatMap(findDefinitionLocation(_, path))
            .map(location =>
              client
                .showLocation(location.getUri(), location.getRange())
                .map(_ => ())
            )
            .getOrElse(Future.unit)
        )
    }

    commandParams.getTextDocument.getUri.toAbsolutePathSafe match {
      case Some(filePath) =>
        getSuperMethodHierarchySymbols(commandParams).flatMap {
          case Nil => Future.unit
          case methodsHierarchy => execute(methodsHierarchy, filePath)
        }
      case _ => Future.unit
    }
  }

  def getGoToSuperMethodLocation(
      params: TextDocumentPositionParams
  ): Option[Location] = {
    for {
      filePath <- params.getTextDocument.getUri.toAbsolutePathSafe
      (symbolOcc, textDocument) <- definitionProvider.symbolOccurrence(
        filePath,
        params.getPosition(),
      )
      findSymbol = symbolHierarchyOps.defaultSymbolSearch(
        filePath,
        textDocument,
      )
      gotoSymbol <- {
        if (symbolOcc.role.isDefinition) {
          // the global symbol table cannot read classes without a Scala 2
          // signature, so the symbol information is needed only here
          findSymbol(symbolOcc.symbol).flatMap { symbolInformation =>
            findSuperMethodSymbol(symbolInformation).orElse {
              superMethodFallbacks.iterator
                .flatMap(
                  _.findSuperMethodSymbol(
                    symbolInformation,
                    textDocument,
                    findSymbol,
                  )
                )
                .nextOption()
            }
          }
        } else {
          Some(symbolOcc.symbol)
        }
      }
      jumpToLocation <- findDefinitionLocation(gotoSymbol, filePath)
    } yield jumpToLocation
  }

  private def askUserToSelectSuperMethod(
      methodSymbols: List[String]
  ): Future[Option[String]] = {
    client
      .metalsQuickPick(
        MetalsQuickPickParams(
          methodSymbols
            .map(symbol =>
              MetalsQuickPickItem(
                symbol,
                formatMethodSymbolForQuickPick(symbol),
              )
            )
            .asJava,
          placeHolder = "Select super method to jump to",
        )
      )
      .asScala
      .mapOptionInside(_.itemId)
  }

  def getSuperMethodHierarchySymbols(
      params: TextDocumentPositionParams
  ): Future[List[String]] =
    getSuperMethodHierarchySymbols(
      params.getTextDocument.getUri,
      params.getPosition,
    )

  def getSuperMethodHierarchySymbols(
      path: String,
      position: Position,
  ): Future[List[String]] = {
    val empty = List.empty[String]
    (for {
      filePath <- path.toAbsolutePathSafe
      case (symbolOcc, textDocument) <-
        definitionProvider.symbolOccurrence(filePath, position)
      symbol = symbolOcc.symbol
      // the global symbol table records no overridden symbols
      symbolInformation =
        symbolHierarchyOps.semanticdbSymbolSearch(textDocument, symbol)
    } yield symbolInformation match {
      case Some(info) =>
        Future.successful(
          SuperMethodProvider.getSuperMethodHierarchy(info.overriddenSymbols)
        )
      case _ if !symbol.isLocal =>
        val doc = new TextDocumentIdentifier(path)
        compilers
          .referencedInfo(new TextDocumentPositionParams(doc, position), symbol)
          .transform(
            _.map(_.fold(empty)(_.overriddenSymbols))
              .map(SuperMethodProvider.getSuperMethodHierarchy)
              .orElse(Success(empty))
          )
      case _ => Future.successful(empty)
    }).getOrElse(Future.successful(empty))
  }

  private def findSuperMethodSymbol(
      symbolInformation: SymbolInformation
  ): Option[String] = {
    SuperMethodProvider.findSuperForMethodOrField(
      symbolInformation
    )
  }

  private def findDefinitionLocation(
      symbol: String,
      source: AbsolutePath,
  ): Option[Location] = {
    definitionProvider
      .fromSymbol(symbol, Some(source))
      .asScala
      .headOption
      .orElse {
        superMethodFallbacks.iterator
          .flatMap(_.findDefinitionLocation(symbol, source))
          .nextOption()
      }
  }

}

object Supermethods {

  /**
   * Formats method symbol to be nicely displayed in QuickPick for user.
   * Tests visualizing how this method works are in class SuperMethodSuite.
   *
   * @param symbol  Symbol string from semanticdb which represents method.
   * @return
   */
  def formatMethodSymbolForQuickPick(symbol: String): String = {
    val replaced = symbol
      .replace("/", ".")
      .replaceAll("\\(.*\\)", "")
    replaced.substring(0, replaced.length - 1)
  }

}

trait SuperMethodFallback {
  def findSuperMethodSymbol(
      methodInfo: SymbolInformation,
      textDocument: TextDocument,
      findSymbol: String => Option[SymbolInformation],
  ): Option[String] = None

  def findDefinitionLocation(
      symbol: String,
      source: AbsolutePath,
  ): Option[Location] = None
}

final class ProtoSuperMethodFallback(
    mbt: MbtWorkspaceSymbolProvider
) extends SuperMethodFallback {
  override def findSuperMethodSymbol(
      methodInfo: SymbolInformation,
      textDocument: TextDocument,
      findSymbol: String => Option[SymbolInformation],
  ): Option[String] = {
    if (!methodInfo.kind.isMethod) return None

    val methodSymbol = Symbol(methodInfo.symbol)
    val enclosingClassSymbol = methodSymbol.owner.value

    findSymbol(enclosingClassSymbol).flatMap { classInfo =>
      classInfo.signature match {
        case ClassSignature(_, parents, _, _) =>
          parents.collectFirst {
            case TypeRef(_, parentSymbol, _)
                if ProtoJavaSymbolMapper.isGrpcStubClassSymbol(parentSymbol) =>
              val methodName = methodSymbol.displayName
              s"$parentSymbol$methodName()."
          }
        case _ => None
      }
    }
  }

  override def findDefinitionLocation(
      symbol: String,
      source: AbsolutePath,
  ): Option[Location] = {
    if (ProtoJavaSymbolMapper.isGrpcStubMethodSymbol(symbol)) {
      mbt.findProtoRpcDefinition(symbol).headOption
    } else {
      None
    }
  }
}
