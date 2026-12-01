package tests.clients

import java.util.concurrent.CompletableFuture

import scala.collection.mutable

import scala.meta.internal.metals.clients.language.DelegatingLanguageClient
import scala.meta.internal.metals.clients.language.NoopLanguageClient

class DelegatingLanguageClientSuite extends munit.FunSuite {

  test("forwards-refresh-requests") {
    val calls = mutable.ListBuffer.empty[String]
    val underlying = new NoopLanguageClient {
      override def refreshSemanticTokens(): CompletableFuture[Void] = {
        calls += "semanticTokens"
        CompletableFuture.completedFuture(null)
      }
      override def refreshCodeLenses(): CompletableFuture[Void] = {
        calls += "codeLenses"
        CompletableFuture.completedFuture(null)
      }
    }
    val client = new DelegatingLanguageClient(underlying)
    client.refreshSemanticTokens().get()
    client.refreshCodeLenses().get()
    assertEquals(calls.toList, List("semanticTokens", "codeLenses"))
  }
}
