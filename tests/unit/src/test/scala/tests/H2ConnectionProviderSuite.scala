package tests

import java.nio.file.Files

import scala.concurrent.Await
import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.Future
import scala.concurrent.duration._

import scala.meta.internal.metals.H2ConnectionProvider
import scala.meta.io.AbsolutePath

class H2ConnectionProviderSuite extends BaseSuite {

  /**
   * A provider whose first connection fails with an error that is not
   * `NonFatal`, so none of the provider's fallbacks apply.
   */
  private def failedOnce(): H2ConnectionProvider = {
    val directory = AbsolutePath(Files.createTempDirectory("metals-h2"))
    var broken = true
    val provider = new H2ConnectionProvider(
      directory = if (broken) throw new LinkageError("boom") else directory,
      name = "failed-once",
      migrations = "/shared-db/migration",
    ) {}
    // munit's intercept does not catch a fatal error
    val failed =
      try { provider.connect(); false }
      catch { case _: LinkageError => true }
    assert(failed)
    broken = false
    provider
  }

  test("connect-after-a-failed-connect") {
    val provider = failedOnce()
    val connection = Await.result(Future(provider.connect()), 20.seconds)
    assert(connection.isValid(1))
    provider.cancel()
  }

  test("cancel-after-a-failed-connect") {
    val provider = failedOnce()
    Await.result(Future(provider.cancel()), 20.seconds)
  }
}
