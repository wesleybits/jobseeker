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
  * To construct these, use the `Stream.begin`, `Stream.beginIterable` and
  * `Stream beginFuture` factories from the `Stream` object.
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
  * them once you're done with them, and that their underlying implementation is
  * impure.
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
final class Stream[In, Out](
    protected var head: Stream.In[In],
    protected var tail: Stream.Out[Out]
)(using ExecutionContext) {

  /** A specialized theater.Sink[T] type instance, defined as
    * `theater.Sink[Out]`. Provided as a convenience to the user.
    */
  type Sink = theater.Sink[Out]

  /** Append a processing step to the current stream.
    *
    * @param fn
    *   A processing step transforming an Out into an A
    * @return
    *   A new stream with the new processing step.
    */
  def map[A](fn: Out => A): Stream[In, A] = this ++ Stream.begin(fn)

  /** Append a processing step that returns some Iterable (supertype of List,
    * Vector, Set, etc)
    *
    * @param fn
    *   A processing step transforming an Out into some Iterable[A]
    * @return
    *   A new stream with the new processing step with the Iterable[A] result
    *   properly flattened
    */
  def mapIterable[A](fn: Out => Iterable[A]): Stream[In, A] =
    this ++ Stream.beginIterable(fn)

  /** Append a processing step that returns a Future.
    *
    * @param fn
    *   A processing step transforming an Out into a Future[A]
    * @return
    *   A new stream with the new processing step with the Future[A] result
    *   properly flattened
    */
  def mapFuture[A](fn: Out => Future[A]): Stream[In, A] =
    this ++ Stream.beginFuture(fn)

  /** Prepend a processing step.
    *
    * @param fn
    *   A processing step to add to the front of the stream
    * @return
    *   A new stream with the processing step as the new head
    */
  def unmap[A](fn: A => In): Stream[A, Out] = Stream.begin(fn) ++ this

  /** Prepend a processing step that returns some Iterable (high-level supertype
    * of List, Vector, Set, etc)
    *
    * @param fn
    *   A processing step to add to the front of the stream
    * @return
    *   A new stream with the flattened processing step as the new head
    */
  def unmapIterable[A](fn: A => Iterable[In]): Stream[A, Out] =
    Stream.beginIterable(fn) ++ this

  /** Prepend a processing step that returns a Future
    *
    * @param fn
    *   A processing step to add to the front of the stream
    * @return
    *   A new stream with the flattened processing step as the new head
    */
  def unmapFuture[A](fn: A => Future[In]): Stream[A, Out] =
    Stream.beginFuture(fn) ++ this

  /** Append a stream to the tail of this one.
    *
    * @param other
    *   The other stream
    * @return
    *   A new, fully connected, stream spanning this head, and the other's tail
    */
  def append[A](other: Stream[Out, A]): Stream[In, A] = {
    this.tail ! Stream.Proto.Subscribe(other.head)
    Stream(this.head, other.tail)
  }

  /** Alias for `append`. Appends a stream to the tail of this one.
    *
    * @param other
    *   The other stream
    * @return
    *   A new, fully connected, stream spanning this head, and the other's tail
    */
  def ++[A](other: Stream[Out, A]): Stream[In, A] = append(other)

  /** Provide a stateful sink actor to collect output. Does not terminate the
    * stream, so further processing can be appended after giving a sink. This is
    * how sinks may be applied mis-stream, and will not effect downstream
    * results, if any.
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
  def sink(sinkActor: Actor[Sink]): Stream[In, Out] = {
    tail ! Stream.Proto.Subscribe(Actor.start[Stream.Proto[Out, ?]] {
      case Stream.Proto.Process(data) => sinkActor ! Sink.Item(data); State.Same
      case Stream.Proto.End           => sinkActor ! Sink.Closed; State.Stop
      case _                          => State.Same
    })

    this
  }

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
  def sink(fn: Sink => Any): Stream[In, Out] = {
    tail ! Stream.Proto.Subscribe(Actor.start[Stream.Proto[Out, ?]] {
      case Stream.Proto.Process(data) => fn(Sink.Item(data)); State.Same
      case Stream.Proto.End           => fn(Sink.Closed); State.Stop
      case _                          => State.Same
    })

    this
  }

  /** Feed the stream a single input.
    *
    * @param elt
    *   The input element
    */
  def apply(elt: In): Unit = head ! Stream.Proto.Process(elt)

  /** Feed the stream an `Iterable[In]` collection of input.
    *
    * @param coll:
    *   The input collection
    */
  def apply(coll: Iterable[In]): Unit = for elt <- coll do apply(elt)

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
  def fanOutTo(outputs: Stream[Out, ?]*): Stream[In, Out] = {
    tail ! Stream.Proto.Subscribe(Actor.start[Stream.Proto[Out, ?]] {
      case Stream.Proto.Process(data) =>
        for out <- outputs do out(data)
        State.Same

      case Stream.Proto.End =>
        for out <- outputs do out.close()
        State.Stop

      case _ =>
        State.Same
    })

    this
  }

  def fanOutTo_nonClosing(outputs: Stream[Out, ?]*): Stream[In, Out] = {
    tail ! Stream.Proto.Subscribe(Actor.start[Stream.Proto[Out, ?]] {
      case Stream.Proto.Process(data) =>
        for out <- outputs do out(data)
        State.Same

      case Stream.Proto.End =>
        State.Stop

      case _ =>
        State.Same
    })

    this
  }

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
  def fanInFrom(inputs: Stream[?, In]*): Stream[In, Out] = {
    def act(inputsOpen: Int): ActorFunction[theater.Sink[In]] = {
      case Sink.Item(data)               => apply(data); State.Same
      case Sink.Closed if inputsOpen > 1 => State.Next(act(inputsOpen - 1))
      case Sink.Closed                   => close(); State.Stop
    }

    val gatherer = Actor.start(act(inputs.length))
    for input <- inputs do input.sink(gatherer)
    this
  }

  /** Fan inputs to this stream from a number of others. Will not propagate
    * closing signals.
    *
    * @param inputs
    *   Streams to read inputs from.
    * @return
    *   This stream
    */
  def fanInFrom_nonClosing(inputs: Stream[?, In]*): Stream[In, Out] = {
    def act(inputsOpen: Int): ActorFunction[theater.Sink[In]] = {
      case Sink.Item(data)               => apply(data); State.Same
      case Sink.Closed if inputsOpen > 1 => State.Next(act(inputsOpen - 1))
      case Sink.Closed                   => State.Stop
    }

    val gatherer = Actor.start(act(inputs.length))
    for input <- inputs do input.sink(gatherer)
    this
  }

  /** Shut down the stream. This renders further processing in this instance
    * impossible after the stream has been fully drained. Returns a Future[Unit]
    * to synchronize on once the stream is finished draining.
    *
    * @return
    *   Future[Unit] that completes only when all other data submitted before
    *   the closing signal is finished processing.
    */
  def close(): Future[Unit] = {
    head ! Stream.Proto.End
    tail.done
  }
}

object Stream {
  private[theater] enum Proto[+A, B] {
    case Subscribe(newSub: In[B])
    case Process(data: A)
    case End extends Proto[Nothing, Any]
  }

  private[theater] type In[A] = Actor[Proto[A, ?]]
  private[theater] type Out[B] = Actor[Proto[?, B]]
  private[theater] type Cell[A, B] = Actor[Proto[A, B]]

  private[theater] def in[A, B](cell: Cell[A, B]): In[A] =
    cell.asInstanceOf

  private[theater] def out[A, B](cell: Cell[A, B]): Out[B] =
    cell.asInstanceOf

  private[theater] type Function[In, Out] = ActorFunction[Proto[In, Out]]

  /** Create a new Stream[A, B] with a single processing step.
    *
    * @param fn
    *   First step in our new stream.
    * @return
    *   A new, single-step stream.
    */
  def begin[A, B](fn: A => B)(using ExecutionContext): Stream[A, B] = {
    def act(subs: Vector[Stream.In[B]]): Stream.Function[A, B] = {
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
    Stream(in(firstCell), out(firstCell))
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
    def act(subs: Vector[Stream.In[B]]): Stream.Function[A, B] = {
      case Proto.Process(data) =>
        for result <- fn(data) do subs.foreach(_ ! Proto.Process(result))
        State.Same

      case Proto.Subscribe(newSub) =>
        State.Next(act(subs :+ newSub))

      case Proto.End =>
        subs.foreach(_ ! Proto.End)
        State.Stop
    }

    val firstCell = Actor.start(act(Vector.empty))
    Stream(in(firstCell), out(firstCell))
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
    def act(
        subs: Vector[Stream.In[B]],
        prior: Future[Unit]
    ): Stream.Function[A, B] = {
      case Proto.Process(data) =>
        State.Next(
          act(
            subs,
            for _ <- prior; result <- fn(data)
            yield subs.foreach(_ ! Proto.Process(result))
          )
        )

      case Proto.Subscribe(newSub) =>
        State.Next(act(subs :+ newSub, prior))

      case Proto.End =>
        for _ <- prior do subs.foreach(_ ! Proto.End)
        State.Stop
    }

    val firstCell = Actor.start(act(Vector.empty, Future.unit))
    Stream(in(firstCell), out(firstCell))
  }
}
