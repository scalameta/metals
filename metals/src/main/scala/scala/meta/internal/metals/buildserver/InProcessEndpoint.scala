package scala.meta.internal.metals.buildserver

import java.io.PrintWriter
import java.lang.reflect.ParameterizedType
import java.lang.reflect.Type
import java.time.LocalTime
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

import scala.annotation.tailrec
import scala.concurrent.ExecutionContext
import scala.util.control.NonFatal

import com.google.gson.Gson
import org.eclipse.lsp4j.jsonrpc.Endpoint
import org.eclipse.lsp4j.jsonrpc.json.MessageJsonHandler
import org.eclipse.lsp4j.jsonrpc.services.GenericEndpoint
import org.eclipse.lsp4j.jsonrpc.services.ServiceEndpoints

/**
 * An lsp4j [[Endpoint]] that dispatches JSON-RPC calls directly to an object
 * running in the same process, without serializing them to JSON.
 *
 * Used together with `ServiceEndpoints.toServiceObject` it replaces a pair of
 * piped streams and lsp4j launchers. This matters for build servers that run
 * inside Metals (like MBT), whose responses can be hundreds of megabytes once
 * serialized, while the in-memory objects share most of their data.
 *
 * It keeps the semantics of a JSON-RPC connection that matter to callers:
 *  - methods are matched by their JSON-RPC name, so the local object doesn't
 *    have to implement the interface the caller uses,
 *  - parameters whose type doesn't match the local method (for example bsp4j
 *    and lsp4j versions of the same structure) are converted through Gson,
 *  - incoming messages are handled one at a time, in order, on
 *    `handlerExecutor`, like lsp4j does on its reader thread,
 *  - responses are completed in order on `responseExecutor`, which should be
 *    the `handlerExecutor` of the endpoint in the other direction,
 *  - cancelling a returned future cancels the local request.
 *
 * @param trace called with a description of each incoming message, without
 *              its parameters, which can be very large
 */
final class InProcessEndpoint(
    local: AnyRef,
    handlerExecutor: InProcessEndpoint.SerialExecutor,
    responseExecutor: InProcessEndpoint.SerialExecutor,
    trace: String => Unit = _ => (),
) extends Endpoint {

  private val delegate = new GenericEndpoint(local)
  private val supportedMethods = ServiceEndpoints.getSupportedMethods(
    local.getClass()
  )
  private lazy val gson: Gson =
    new MessageJsonHandler(supportedMethods).getGson()

  override def notify(method: String, parameter: Any): Unit = {
    trace(s"notification '$method'")
    handlerExecutor.execute { () =>
      try delegate.notify(method, convert(method, parameter))
      catch {
        case NonFatal(e) =>
          scribe.error(s"Failed to handle in-process notification '$method'", e)
      }
    }
  }

  override def request(method: String, parameter: Any): CompletableFuture[?] = {
    trace(s"request '$method'")
    val result = new CompletableFuture[Any]()
    handlerExecutor.execute { () =>
      if (!result.isDone()) {
        val response: CompletableFuture[?] =
          try delegate.request(method, convert(method, parameter))
          catch {
            case NonFatal(e) => CompletableFuture.failedFuture(e)
            case oom: OutOfMemoryError =>
              // the caller would wait forever if we didn't respond
              responseExecutor.execute { () =>
                result.completeExceptionally(oom)
              }
              throw oom
          }
        result.whenComplete { (_, _) =>
          if (result.isCancelled()) response.cancel(true): Unit
        }
        response.whenComplete { (value, error) =>
          responseExecutor.execute { () =>
            if (error == null) result.complete(value): Unit
            else result.completeExceptionally(unwrap(error)): Unit
          }
        }: Unit
      }
    }
    result
  }

  private def unwrap(error: Throwable): Throwable =
    error match {
      case e: CompletionException if e.getCause() != null => e.getCause()
      case e => e
    }

  /**
   * Returns the parameter as the type the local method expects, converting it
   * through JSON only if it's not an instance of that type already.
   */
  private def convert(method: String, parameter: Any): Any =
    Option(supportedMethods.get(method)).map(_.getParameterTypes()) match {
      case Some(Array(expected)) if parameter != null =>
        if (rawClass(expected).exists(_.isInstance(parameter))) parameter
        else gson.fromJson(gson.toJsonTree(parameter), expected)
      case _ => parameter
    }

  private def rawClass(tpe: Type): Option[Class[?]] =
    tpe match {
      case cls: Class[?] => Some(cls)
      case parameterized: ParameterizedType =>
        rawClass(parameterized.getRawType)
      case _ => None
    }
}

object InProcessEndpoint {

  /**
   * Connects a client and a server object running in the same process.
   *
   * @param trace if defined, each message gets a line similar to the lsp4j
   *              trace, but without its parameters
   * @return proxies to use in place of lsp4j remote proxies: the first one is
   *         used by the client to call the server, the second by the server to
   *         call the client.
   */
  def connect[Server, Client](
      server: AnyRef,
      serverInterface: Class[Server],
      client: AnyRef,
      clientInterface: Class[Client],
      trace: Option[PrintWriter] = None,
  )(using ec: ExecutionContext): (Server, Client) = {
    def tracer(direction: String): String => Unit =
      trace match {
        case Some(writer) =>
          message =>
            writer.synchronized {
              writer.println(
                s"[Trace - ${LocalTime.now()}] $direction $message."
              )
              writer.flush()
            }
        case None => _ => ()
      }
    val toServer = new SerialExecutor(ec)
    val toClient = new SerialExecutor(ec)
    val serverProxy = ServiceEndpoints.toServiceObject(
      new InProcessEndpoint(server, toServer, toClient, tracer("Sending")),
      serverInterface,
    )
    val clientProxy = ServiceEndpoints.toServiceObject(
      new InProcessEndpoint(client, toClient, toServer, tracer("Received")),
      clientInterface,
    )
    (serverProxy, clientProxy)
  }

  /**
   * Runs tasks on the underlying execution context one at a time, in the order
   * they were submitted.
   */
  final class SerialExecutor(underlying: ExecutionContext) extends Executor {
    private val queue = new ConcurrentLinkedQueue[Runnable]()
    private val running = new AtomicBoolean(false)

    override def execute(task: Runnable): Unit = {
      queue.add(task)
      schedule()
    }

    private def schedule(): Unit =
      if (!queue.isEmpty() && running.compareAndSet(false, true))
        underlying.execute(() => drain())

    private def drain(): Unit =
      try runAll()
      finally {
        running.set(false)
        schedule()
      }

    @tailrec
    private def runAll(): Unit = {
      val task = queue.poll()
      if (task != null) {
        try task.run()
        catch {
          case NonFatal(e) => scribe.error("In-process BSP task failed", e)
        }
        runAll()
      }
    }
  }
}
