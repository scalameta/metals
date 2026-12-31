package scala.meta.internal.metals

import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.concurrent.Promise

import scala.meta.internal.metals.Interruptable.MetalsCancelException

class Interruptable[+T] private (
    futureIn: Future[T],
    val cancelable: Cancelable,
) {

  def future(using
      executor: ExecutionContext,
      cancelPromise: CancelSwitch,
  ): Future[T] = futureIn.map(
    if (cancelPromise.promise.isCompleted) throw MetalsCancelException else _
  )

  def flatMap[S](
      f: T => Interruptable[S]
  )(using
      ExecutionContext,
      CancelSwitch,
  ): Interruptable[S] = {
    val mutCancel =
      cancelable match {
        case c: MutableCancelable => c
        case c => new MutableCancelable().add(c)
      }
    val newFuture = future.flatMap { res =>
      val i = f(res)
      mutCancel.add(i.cancelable)
      i.future
    }
    new Interruptable(newFuture, mutCancel)
  }

  def map[S](
      f: T => S
  )(using
      ExecutionContext,
      CancelSwitch,
  ): Interruptable[S] =
    new Interruptable(future.map(f(_)), cancelable)

  def recover[U >: T](
      pf: PartialFunction[Throwable, U]
  )(using
      ExecutionContext,
      CancelSwitch,
  ): Interruptable[U] = {
    val pf0: PartialFunction[Throwable, U] = { case MetalsCancelException =>
      throw MetalsCancelException
    }
    new Interruptable(future.recover(pf0.orElse(pf)), cancelable)
  }

  /**
   * Like `recover`, but the result completes only after the recovering
   * `Interruptable` does.
   */
  def recoverWith[U >: T](
      pf: PartialFunction[Throwable, Interruptable[U]]
  )(using
      ExecutionContext,
      CancelSwitch,
  ): Interruptable[U] = {
    val mutCancel = new MutableCancelable().add(cancelable)
    val pf0: PartialFunction[Throwable, Future[U]] = {
      case MetalsCancelException => Future.failed(MetalsCancelException)
    }
    val recovered = pf.andThen { i =>
      mutCancel.add(i.cancelable)
      i.future
    }
    new Interruptable(future.recoverWith(pf0.orElse(recovered)), mutCancel)
  }

  def toCancellable(using cancelPromise: CancelSwitch): CancelableFuture[T] =
    CancelableFuture(
      futureIn,
      () => { cancelPromise.promise.trySuccess(()): Unit; cancelable.cancel() },
    )
}

object Interruptable {
  def successful[T](result: T) =
    new Interruptable(Future.successful(result), Cancelable.empty)

  object MetalsCancelException extends RuntimeException
  extension [T](future: Future[T]) {
    def withInterrupt: Interruptable[T] =
      new Interruptable(future, Cancelable.empty)
  }

  extension [T](future: CancelableFuture[T]) {
    def withInterrupt: Interruptable[T] =
      new Interruptable(future.future, future.cancelable)
  }
}

opaque type CancelSwitch = Promise[Unit]

object CancelSwitch {
  def apply(promise: Promise[Unit]): CancelSwitch = promise

  extension (switch: CancelSwitch) def promise: Promise[Unit] = switch
}
