package scala.meta.metals

import scala.meta.internal.metals.WorkspaceLspService

/**
 * According to the spec, the server waits for the `initialize` request to be
 * sent. After that, the server sends the `initialized` notification to the
 * client. Next, the server is fully working and can receive requests and
 * notifications from the client.
 */
enum ServerState {
  case Started
  case Initialized(service: WorkspaceLspService)
  case ShuttingDown(service: WorkspaceLspService)
}
