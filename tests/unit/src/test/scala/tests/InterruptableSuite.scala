package tests

import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.concurrent.Promise

import scala.meta.internal.metals.CancelSwitch
import scala.meta.internal.metals.Interruptable
import scala.meta.internal.metals.Interruptable.*
import scala.meta.internal.metals.OutOfMemory

class InterruptableSuite extends BaseSuite {

  given ExecutionContext = ExecutionContext.global

  test("recover-with-waits-for-cleanup") {
    given CancelSwitch = CancelSwitch(Promise[Unit]())
    val error = new OutOfMemoryError("Java heap space")
    val cleanupStarted = Promise[Unit]()
    val cleanup = Promise[Unit]()
    val failed: Interruptable[Int] = Future.failed(error).withInterrupt
    val result = failed.recoverWith { case e =>
      cleanupStarted.trySuccess(())
      cleanup.future.withInterrupt.flatMap(_ => Future.failed(e).withInterrupt)
    }.future

    for {
      _ <- cleanupStarted.future
      _ = assert(!result.isCompleted)
      _ = cleanup.success(())
      obtained <- result.failed
    } yield assertEquals(OutOfMemory.unapply(obtained), Some(error))
  }

  test("recover-with-does-not-handle-cancellation") {
    val cancelPromise = Promise[Unit]()
    given CancelSwitch = CancelSwitch(cancelPromise)
    cancelPromise.success(())
    val result = Interruptable
      .successful(1)
      .recoverWith { case _ => Interruptable.successful(2) }
      .future
    result.failed.map(e => assert(e eq MetalsCancelException, e))
  }
}
