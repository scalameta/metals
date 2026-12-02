package tests

import scala.meta.internal.metals.InitializationOptions
import scala.meta.internal.metals.Messages
import scala.meta.internal.metals.ServerCommands

class DoctorHttpLspSuite extends BaseLspSuite("doctor-http") {
  override protected def initializationOptions: Option[InitializationOptions] =
    Some(
      TestingServer.TestDefault.copy(
        executeClientCommandProvider = Some(false),
        isHttpEnabled = Some(false),
      )
    )

  private def startHttpMessage: String =
    Messages.StartHttpServer.params().getMessage()

  private def declineHttpStartup(): Unit = {
    client.showMessageRequestHandler = params =>
      Option.when(params.getMessage() == startHttpMessage)(
        Messages.StartHttpServer.notNow
      )
  }

  test("refresh-with-http-disabled", withoutVirtualDocs = true) {
    declineHttpStartup()
    for {
      _ <- server.initialize()
      _ = client.messageRequests.clear()
    } yield {
      server.fullServer.doctor.executeRefreshDoctor()

      assert(client.messageRequests.contains(startHttpMessage))
      assert(client.showMessages.isEmpty)
    }
  }

  test("open-with-http-disabled", withoutVirtualDocs = true) {
    declineHttpStartup()
    for {
      _ <- server.initialize()
      _ = client.messageRequests.clear()
      _ <- server.executeCommand(ServerCommands.RunDoctor)
    } yield {
      assert(client.messageRequests.contains(startHttpMessage))
      assert(client.showMessages.isEmpty)
    }
  }
}
