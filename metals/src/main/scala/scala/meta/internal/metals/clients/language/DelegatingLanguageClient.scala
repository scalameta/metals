package scala.meta.internal.metals.clients.language

import java.util as ju
import java.util.concurrent.CompletableFuture

import scala.meta.internal.tvp.*

import org.eclipse.lsp4j.ApplyWorkspaceEditParams
import org.eclipse.lsp4j.ApplyWorkspaceEditResponse
import org.eclipse.lsp4j.ConfigurationParams
import org.eclipse.lsp4j.ExecuteCommandParams
import org.eclipse.lsp4j.LogTraceParams
import org.eclipse.lsp4j.MessageActionItem
import org.eclipse.lsp4j.MessageParams
import org.eclipse.lsp4j.ProgressParams
import org.eclipse.lsp4j.PublishDiagnosticsParams
import org.eclipse.lsp4j.RegistrationParams
import org.eclipse.lsp4j.ShowDocumentParams
import org.eclipse.lsp4j.ShowDocumentResult
import org.eclipse.lsp4j.ShowMessageRequestParams
import org.eclipse.lsp4j.TextDocumentContentRefreshParams
import org.eclipse.lsp4j.UnregistrationParams
import org.eclipse.lsp4j.WorkDoneProgressCreateParams
import org.eclipse.lsp4j.WorkspaceFolder

class DelegatingLanguageClient(var underlying: MetalsLanguageClient)
    extends MetalsLanguageClient {

  override def shutdown(): Unit = {
    underlying.shutdown()
  }

  override def metalsSyncStatus(params: MetalsSyncStatusParams): Unit = {
    underlying.metalsSyncStatus(params)
  }

  override def metalsSyncModes(params: MetalsSyncModesParams): Unit = {
    underlying.metalsSyncModes(params)
  }

  override def showMessageRequest(
      params: ShowMessageRequestParams,
      defaultTo: () => MessageActionItem,
  ): CompletableFuture[MessageActionItem] = {
    underlying.showMessageRequest(params, defaultTo)
  }

  override def registerCapability(
      params: RegistrationParams
  ): CompletableFuture[Void] = {
    underlying.registerCapability(params)
  }

  override def unregisterCapability(
      params: UnregistrationParams
  ): CompletableFuture[Void] = {
    underlying.unregisterCapability(params)
  }

  override def applyEdit(
      params: ApplyWorkspaceEditParams
  ): CompletableFuture[ApplyWorkspaceEditResponse] = {
    underlying.applyEdit(params)
  }

  override def metalsStatus(params: MetalsStatusParams): Unit = {
    underlying.metalsStatus(params)
  }

  override def telemetryEvent(value: Any): Unit = {
    underlying.telemetryEvent(value)
  }

  override def publishDiagnostics(
      diagnostics: PublishDiagnosticsParams
  ): Unit = {
    underlying.publishDiagnostics(diagnostics)
  }

  override def showMessage(params: MessageParams): Unit = {
    underlying.showMessage(params)
  }

  override def showMessageRequest(
      params: ShowMessageRequestParams
  ): CompletableFuture[MessageActionItem] = {
    underlying.showMessageRequest(params)
  }

  override def logMessage(message: MessageParams): Unit = {
    underlying.logMessage(message)
  }

  override def metalsExecuteClientCommand(
      params: ExecuteCommandParams
  ): Unit = {
    underlying.metalsExecuteClientCommand(params)
  }

  override def rawMetalsInputBox(
      params: MetalsInputBoxParams
  ): CompletableFuture[RawMetalsInputBoxResult] = {
    underlying.rawMetalsInputBox(params)
  }

  override def rawMetalsReadClipboard()
      : CompletableFuture[RawMetalsReadClipboardResult] = {
    underlying.rawMetalsReadClipboard()
  }

  override def rawMetalsQuickPick(
      params: MetalsQuickPickParams
  ): CompletableFuture[RawMetalsQuickPickResult] = {
    underlying.rawMetalsQuickPick(params)
  }

  override def metalsTreeViewDidChange(
      params: TreeViewDidChangeParams
  ): Unit = {
    underlying.metalsTreeViewDidChange(params)
  }

  override def refreshModel(): CompletableFuture[Unit] =
    underlying.refreshModel()

  override def refreshInlayHints(): CompletableFuture[Void] = {
    underlying.refreshInlayHints()
  }

  // `LanguageClient` default methods throw `UnsupportedOperationException`,
  // so every one of them has to be forwarded explicitly.
  override def refreshSemanticTokens(): CompletableFuture[Void] =
    underlying.refreshSemanticTokens()

  override def refreshCodeLenses(): CompletableFuture[Void] =
    underlying.refreshCodeLenses()

  override def refreshInlineValues(): CompletableFuture[Void] =
    underlying.refreshInlineValues()

  override def refreshDiagnostics(): CompletableFuture[Void] =
    underlying.refreshDiagnostics()

  override def refreshFoldingRanges(): CompletableFuture[Void] =
    underlying.refreshFoldingRanges()

  override def refreshTextDocumentContent(
      params: TextDocumentContentRefreshParams
  ): CompletableFuture[Void] =
    underlying.refreshTextDocumentContent(params)

  override def showDocument(
      params: ShowDocumentParams
  ): CompletableFuture[ShowDocumentResult] =
    underlying.showDocument(params)

  override def workspaceFolders(): CompletableFuture[ju.List[WorkspaceFolder]] =
    underlying.workspaceFolders()

  override def logTrace(params: LogTraceParams): Unit =
    underlying.logTrace(params)

  override def configuration(
      configurationParams: ConfigurationParams
  ): CompletableFuture[ju.List[Object]] =
    underlying.configuration(configurationParams)

  override def createProgress(
      params: WorkDoneProgressCreateParams
  ): CompletableFuture[Void] = underlying.createProgress(params)

  override def notifyProgress(params: ProgressParams): Unit =
    underlying.notifyProgress(params)

  override def metalsCreateTerminal(
      params: MetalsCreateTerminalParams
  ): Unit =
    underlying.metalsCreateTerminal(params)

  override def metalsEndTerminal(params: MetalsEndTerminalParams): Unit =
    underlying.metalsEndTerminal(params)

  override def metalsTerminalOutput(
      params: MetalsTerminalOutputParams
  ): Unit =
    underlying.metalsTerminalOutput(params)
}
