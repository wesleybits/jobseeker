package theater

import scala.concurrent.{ExecutionContext, Future, Promise}
import scala.util.Try
import java.util.concurrent.LinkedTransferQueue
import java.util.concurrent.Executors

/** Sink[+T]
  *
  * Input protocol for sink actors. If you're working with streams, you will
  * want to use sinks to be able to collect, aggregate, and handle streaming
  * output.
  *
  * Specific Sink[T] protocols specialized to a stream's output type are
  * provided by the instance.
  */
enum Sink[+T] {

  /** Indicates the stream has been closed, and no further data will be
    * provided. On receipt, it's a good idea to finish up, and `State.stop` your
    * actor.
    */
  case Closed extends Sink[Nothing]

  /** Indicates a new data item has been emitted by the stream.
    *
    * @param item
    *   The new data blob fresh out the stream
    */
  case Item(item: T)
}

extension [T](actor: Actor[Sink[T]]) {

  /** Fan-in operator: Feeds outputs from a collection of streams into a single
    * sink. All streams must finish with the same output type. The `Sink.Closed`
    * signal is only propagated after all streams have been drained and closed.
    *
    * @param inputs
    *   a collection of Streams outputting elements of T
    */
  def fanInFrom(inputs: Stream[?, T]*)(using ExecutionContext): Unit = {
    def act(left: Int): ActorFunction[Sink[T]] = {
      case signal @ Sink.Item(_)   => actor ! signal; State.Same
      case Sink.Closed if left > 1 => State.Next(act(left - 1))
      case signal @ Sink.Closed    => actor ! signal; State.Stop
    }

    val fanin = Actor.start(act(inputs.length))
    inputs.foreach(_.sink(fanin))
  }
}

/** This implements a headless processing pipeline. Elements to process can be
  * sent in via `apply`. Streams are constructed with `Stream.begin`, and output
  * is gathered by giving an `Actor[stream.Sink]` to the `stream.sink` method.
  * Once you're done giving input to the Stream, be sure to `close` it to signal
  * the end of processing to the stream's probes and sinks.
  *
  * Streams are composed of Actors. Every processing step is wrapped in it's own
  * Actor to ensure that every step can run concurrently. This is also why users
  * are expected to write their own actors to sink data out of the ends of their
  * own streams.
  *
  * The implementation itself is **NOT** immutable, but it has immutable
  * behavior, so care must be taken when composing streams (this does let you
  * get away with certain, possibly useful, shenanigans that I'm just gonna let
  * you get away with). `map*` and `unmap*` functions will always return the
  * updated stream, so be sure to capture the result rather than discard it.
  * Nothing sucks more than trying to sink a stream early, or apply inputs late.
  *
  * Streams are lightweight enough to be disposable. Just be sure to `close`
  * them once you're done with them.
  *
  * `map`, `mapSeq`, and `mapFuture` append processing steps to the end of the
  * stream.
  *
  * `unmap`, `unmapSeq`, and `unmapFuture` prepend processing steps to the head
  * of the stream.
  *
  * Streams may be appended end-to-end with `append` or `++`.
  *
  * Values can be applied to streams like functions. Streams either accept
  * single elements, or iterable collections of elements.
  *
  * Streams must be `closed` once all input has been consumed. Once closed, a
  * stream will not produce any further output. Closing a stream will allow it
  * to fully drain. This will also signal to your sinks that processing is
  * finished.
  *
  * Streams are eager and greedy. Ensure that your sinks are in place before
  * feeding in any data. Failure to do this will incur data losses.
  *
  * Be sure that you close your streams once all your data has been fed in. It'
  * s the only way to signal completion to your sinks.
  *
  * Once a Stream is closed, it is effectively useless. Rebuild a new stream if
  * you need to do further processing. It's useful to treat streams as
  * disposable, anyway.
  */
sealed trait Stream[In, Out] {

  /** A specialized theater.Sink[T] type instance, defined as
    * `theater.Sink[Out]`. Provided as a convenience to the user.
    */
  final type Sink = theater.Sink[Out]

  /** Append a processing step to the current stream.
    *
    * @param fn
    *   A processing step transforming an Out into an A
    * @return
    *   A new stream with the new processing step.
    */
  def map[A](fn: Out => A): Stream[In, A]

  /** Append a processing step that returns some Iterable (supertype of List,
    * Vector, Set, etc)
    *
    * @param fn
    *   A processing step transforming an Out into some Iterable[A]
    * @return
    *   A new stream with the new processing step with the Iterable[A] result properly flattened
    */
  def mapIterable[A](fn: Out => Iterable[A]): Stream[In, A]

  /** Append a processing step that returns a Future.
    *
    * @param fn
    *   A processing step transforming an Out into a Future[A]
    * @return
    *   A new stream with the new processing step with the Future[A] result properly flattened
    */
  def mapFuture[A](fn: Out => Future[A]): Stream[In, A]

  /** Prepend a processing step.
    *
    * @param fn
    *   A processing step to add to the front of the stream
    * @return
    *   A new stream with the processing step as the new head
    */
  def unmap[A](fn: A => In): Stream[A, Out]

  /** Prepend a processing step that returns some Iterable (high-level supertype
    * of List, Vector, Set, etc)
    *
    * @param fn
    *   A processing step to add to the front of the stream
    * @return
    *   A new stream with the flattened processing step as the new head
    */
  def unmapIterable[A](fn: A => Iterable[In]): Stream[A, Out]

  /** Prepend a processing step that returns a Future
    *
    * @param fn
    *   A processing step to add to the front of the stream
    * @return
    *   A new stream with the flattened processing step as the new head
    */
  def unmapFuture[A](fn: A => Future[In]): Stream[A, Out]

  /** Append a stream to the tail of this one.
    *
    * @param other
    *   The other stream
    * @return
    *   A new, fully connected, stream spanning this head, and the other's tail
    */
  def append[A](other: Stream[Out, A]): Stream[In, A]

  /** Alias for `append`. Appends a stream to the tail of this one.
    *
    * @param other
    *   The other stream
    * @return
    *   A new, fully connected, stream spanning this head, and the other's tail
    */
  final def ++[A](other: Stream[Out, A]): Stream[In, A] = append(other)

  /** Provide a stateful sink actor to collect output. Does not terminate the
    * stream, so further processing can be appended after giving a sink. Sinks
    * may be applied mis-stream, and will not effect downstream results, if any.
    *
    * See `theater.Sink[+T]` for details on the protocol to implement.
    *
    * Be mindful that this operation has side-effects: that being the sink is 
    * statefully added as a subscriber for the tail of this stream.
    *
    * @param sinkActor
    *   The sink as an Actor[this.Sink]
    * @return
    *   This stream.
    */
  def sink(sinkActor: Actor[Sink]): Stream[In, Out]

  /** Alternative to giving an actor, a function can be provided instead. This
    * can be use to receive output from the stream, with a signal to indicate
    * that the stream has been closed. Sinks may be applied midstream, and will
    * not effect downstream results, if any.
    *
    * See `theater.Sink[+T]` for details on the input datatype.
    *
    * @param fn
    *   The functional sink.
    * @return
    *   Stream[In, Out]
    */
  def sink(fn: Sink => Any): Stream[In, Out]

  /** Feed the stream a single input.
    *
    * @param elt
    *   The input element
    */
  def apply(elt: In): Unit

  /** Feed the stream an `Iterable[In]` collection of input.
    *
    * @param coll:
    *   The input collection
    */
  def apply(coll: Iterable[In]): Unit

  /** Automatically route outputs from this stream to a collection of other
    * streams. This will also automatically route closeing signals once this
    * stream is closed and fully drained.
    *
    * If you don't intend for closing signals to propagate, do kindly give
    * `fanOutTo_nonClosing` a looking-over.
    *
    * @param outputs
    *   The streams to fan outputs to.
    * @return
    *   This stream.
    */
  def fanOutTo(outputs: Stream[Out, ?]*): Stream[In, Out]

  def fanOutTo_nonClosing(outputs: Stream[Out, ?]*): Stream[In, Out]

  /** Fan inputs into thie stream from a number of others. Will propagate
    * closing signals once all input streams have been closed and fully drained.
    *
    * If you don't want the closing signal propagated, use
    * `fanInFrom_nonClosing` instead.
    *
    * @param inputs
    *   Streams to read input from.
    * @return:
    *   This stream
    */
  def fanInFrom(inputs: Stream[?, In]*): Stream[In, Out]

  /** Fan inputs to this stream from a number of others. Will not propagate
    * closing signals.
    *
    * @param inputs
    *   Streams to read inputs from.
    * @return
    *   This stream
    */
  def fanInFrom_nonClosing(inputs: Stream[?, In]*): Stream[In, Out]

  /** Shut down the stream. This renders further processing in this instance
    * impossible after the stream has been fully drained. Returns a Future[Unit]
    * to synchronize on once the stream is finished draining.
    *
    * @return
    *   Future[Unit] that completes only when all other data submitted before 
    *   the closing signal is finished processing.
    */
  def close(): Future[Unit]
}

object Stream {

  /** Create a new Stream[A, B] with a single processing step.
    *
    * @param fn
    *   First step in our new stream.
    * @return
    *   A new, single-step stream.
    */
  def begin[A, B](fn: A => B)(using ExecutionContext): Stream[A, B] = {
    def act(subs: Vector[StreamIn[B]]): StreamFunction[A, B] = {
      case Proto.Process(data) =>
        val result = fn(data)
        subs.foreach(_ ! Proto.Process(result))
        State.Same

      case Proto.Subscribe(newSub) =>
        State.Next(act(subs :+ newSub))

      case Proto.End =>
        subs.foreach(_ ! Proto.End)
        State.Stop
    }

    val firstCell = Actor.start(act(Vector.empty))
    Impl(in(firstCell), out(firstCell))
  }

  /** Create a new Stream[A, B] with a single processing step. This is for
    * functions that return some Seq.
    *
    * @param fn
    *   The first step in our new stream.
    * @return
    *   A new single-step stream.
    */
  def beginIterable[A, B](
      fn: A => Iterable[B]
  )(using ExecutionContext): Stream[A, B] = {
    def act(subs: Vector[StreamIn[B]]): StreamFunction[A, B] = {
      case Proto.Process(data) =>
        fn(data).foreach(result => subs.foreach(_ ! Proto.Process(result)))
        State.Same

      case Proto.Subscribe(newSub) =>
        State.Next(act(subs :+ newSub))

      case Proto.End =>
        subs.foreach(_ ! Proto.End)
        State.Stop
    }

    val firstCell = Actor.start(act(Vector.empty))
    Impl(in(firstCell), out(firstCell))
  }

  /** Create a new Stream[A, B] with a single processing step. This is for
    * functions that return some Future.
    *
    * @param fn:
    *   The first step in our stream.
    * @return
    *   A new single-step stream.
    */
  def beginFuture[A, B](
      fn: A => Future[B]
  )(using ExecutionContext): Stream[A, B] = {
    def act(subs: Vector[StreamIn[B]]): StreamFunction[A, B] = {
      case Proto.Process(data) =>
        fn(data).foreach(result => subs.foreach(_ ! Proto.Process(result)))
        State.Same

      case Proto.Subscribe(newSub) =>
        State.Next(act(subs :+ newSub))

      case Proto.End =>
        subs.foreach(_ ! Proto.End)
        State.Stop
    }

    val firstCell = Actor.start(act(Vector.empty))
    Impl(in(firstCell), out(firstCell))
  }

  private enum Proto[+In, Out] {
    case Subscribe(newSub: StreamIn[Out])
    case Process(data: In)
    case End extends Proto[Nothing, Any]
  }

  private type StreamIn[In] = Actor[Proto[In, ?]]
  private type StreamOut[Out] = Actor[Proto[?, Out]]
  private type StreamCell[In, Out] = Actor[Proto[In, Out]]

  private def in[A, B](cell: StreamCell[A, B]): StreamIn[A] = cell.asInstanceOf
  private def out[A, B](cell: StreamCell[A, B]): StreamOut[B] =
    cell.asInstanceOf

  private type StreamFunction[In, Out] = ActorFunction[Proto[In, Out]]

  private case class Impl[In, Out](head: StreamIn[In], tail: StreamOut[Out])(
      using ExecutionContext
  ) extends Stream[In, Out] {
    def map[A](fn: Out => A): Stream[In, A] =
      this ++ begin(fn)

    def mapIterable[A](fn: Out => Iterable[A]): Stream[In, A] =
      this ++ beginIterable(fn)

    def mapFuture[A](fn: Out => Future[A]): Stream[In, A] =
      this ++ beginFuture(fn)

    def unmap[A](fn: A => In): Stream[A, Out] =
      begin(fn) ++ this

    def unmapIterable[A](fn: A => Iterable[In]): Stream[A, Out] =
      beginIterable(fn) ++ this

    def unmapFuture[A](fn: A => Future[In]): Stream[A, Out] =
      beginFuture(fn) ++ this

    def append[Out2](other: Stream[Out, Out2]): Stream[In, Out2] = other match {
      case Impl(otherHead, otherTail) =>
        tail ! Proto.Subscribe(otherHead)
        Impl(head, otherTail)
    }

    def apply(data: In): Unit =
      head ! Proto.Process(data)

    def apply(iter: Iterable[In]): Unit =
      iter.foreach(elt => head ! Proto.Process(elt))

    def fanOutTo(outputs: Stream[Out, ?]*): Stream[In, Out] = {
      val router = Actor.start[Sink] {
        case Sink.Item(data) => outputs.foreach(_(data)); State.Same
        case Sink.Closed     => outputs.foreach(_.close()); State.Stop
      }

      sink(router)
    }

    def fanOutTo_nonClosing(outputs: Stream[Out, ?]*): Stream[In, Out] = {
      val router = Actor.start[Sink] {
        case Sink.Item(data) => outputs.foreach(_(data)); State.Same
        case Sink.Closed     => State.Stop
      }

      sink(router)
    }

    def fanInFrom(inputs: Stream[?, In]*): Stream[In, Out] = {
      def act(inputsLeft: Int): ActorFunction[theater.Sink[In]] = {
        case Sink.Item(data)               => this(data); State.Same
        case Sink.Closed if inputsLeft > 1 => State.Next(act(inputsLeft - 1))
        case Sink.Closed                   => this.close(); State.Stop
      }

      val router = Actor.start(act(inputs.length))
      inputs.foreach(_.sink(router))
      this
    }

    def fanInFrom_nonClosing(inputs: Stream[?, In]*): Stream[In, Out] = {
      val router = Actor.start[theater.Sink[In]] {
        case Sink.Item(data) => this(data); State.Same
        case _               => State.Same
      }

      inputs.foreach(_.sink(router))
      this
    }

    def sink(fn: Sink => Any): Stream[In, Out] = {
      tail ! Proto.Subscribe(Actor.start[Proto[Out, ?]] {
        case Proto.Process(data) => fn(Sink.Item(data)); State.Same
        case Proto.End           => fn(Sink.Closed); State.Stop
        case _                   => State.Same
      })

      this
    }

    def sink(sinkActor: Actor[Sink]): Stream[In, Out] = {
      tail ! Proto.Subscribe(Actor.start[Proto[Out, ?]] {
        case Proto.Process(data) => sinkActor ! Sink.Item(data); State.Same
        case Proto.End           => sinkActor ! Sink.Closed; State.Stop
        case _                   => State.Same
      })

      this
    }

    def close(): Future[Unit] = {
      val promise = Promise[Unit]()
      tail ! Proto.Subscribe(Actor.start {
        case Proto.Process(_)                  => State.Same
        case Proto.Subscribe(_)                => State.Same
        case Proto.End if !promise.isCompleted =>
          promise.success(()); State.Stop
        case Proto.End => State.Stop
      })
      head ! Proto.End
      promise.future
    }
  }
}
