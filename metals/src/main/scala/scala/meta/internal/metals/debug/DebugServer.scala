package scala.meta.internal.metals.debug

import java.net.URI

import scala.compiletime.uninitialized
import scala.concurrent.ExecutionContext
import scala.concurrent.Future

import scala.meta.internal.metals.Cancelable

final class DebugServer(
    val sessionName: String,
    val uri: URI,
    connect: () => Future[DebugProxy],
)(implicit ec: ExecutionContext)
    extends Cancelable {
  @volatile private var isCancelled = false
  @volatile private var proxy: DebugProxy = uninitialized

  lazy val listen: Future[Unit] = {
    def loop: Future[Unit] = {
      connect().flatMap { proxy =>
        this.proxy = proxy

        if (isCancelled) Future(proxy.cancel())
        else {
          proxy.listen.flatMap {
            case DebugProxy.ExitStatus.Terminated => Future.unit
            case DebugProxy.ExitStatus.Restarted => loop
          }
        }
      }
    }

    loop
  }

  override def cancel(): Unit = {
    isCancelled = true
    if (proxy != null) proxy.cancel()
  }
}
