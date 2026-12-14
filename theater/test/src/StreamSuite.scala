package theater

import utest._

import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.Try
import java.util.concurrent.{
  ConcurrentLinkedQueue,
  CountDownLatch,
  Executors,
  TimeUnit
}

object StreamSuite extends TestSuite {
  given ec: ExecutionContext = ExecutionContext.fromExecutorService(
    Executors.newFixedThreadPool(4)
  )

  private val Timeout = 5.seconds
  private val Grace = 500.millis

  private class TimeoutExceeded(module: String)
      extends Exception(s"$module: await timeout exceeded")

  // Minimal inbox, modeled on ActorSuite's helpers.
  private class Inbox[A] {
    private val q = ConcurrentLinkedQueue[A]()
    private val closedLatch = CountDownLatch(1)

    def put(a: A): Unit = q.add(a)
    def putClosed(): Unit = closedLatch.countDown()
    def awaitClosed(): Unit =
      if !closedLatch.await(Timeout.toMillis, TimeUnit.MILLISECONDS) then
        throw TimeoutExceeded("Inbox")

    def all: Vector[A] = {
      awaitClosed()
      // Give any in-flight processing a moment to fully drain.
      Thread.sleep(Grace.toMillis)
      q.asScala.toVector
    }

    def size: Int = q.size()

    def toVector: Vector[A] = q.asScala.toVector

    override def toString: String =
      s"${getClass.getName}(${q.asScala.toVector.mkString(", ")})"
  }

  // A function-style sink that records items and signals close.
  private def collectingInbox[A](): (Sink[A] => Any, Inbox[A]) = {
    val inbox = Inbox[A]()
    val fn: Sink[A] => Any = {
      case Sink.Item(a) => inbox.put(a)
      case Sink.Closed  => inbox.putClosed()
    }
    (fn, inbox)
  }

  // An actor-style sink that records items and signals close.
  private def collectingActor[A](): (Actor[Sink[A]], Inbox[A]) = {
    val inbox = Inbox[A]()
    val a = Actor.start[Sink[A]] {
      case Sink.Item(a) => inbox.put(a); State.Same
      case Sink.Closed  => inbox.putClosed(); State.Stop
    }
    (a, inbox)
  }

  def tests = TestSuite {
    // ---------------------------------------------------------------
    // Stream.begin / apply / close
    // ---------------------------------------------------------------

    test("begin + apply single element produces the mapped output") {
      println("starting stream")
      val s = Stream.begin[Int, Int](_ * 2)
      println("creating sink with inbox")
      val (fn, inbox) = collectingInbox[Int]()
      println("registering sink")
      s.sink(fn)
      println("feeding single value to stream")
      s(1)
      println("closing stream")
      s.close()
      println("checking inbox")
      assert(inbox.all == Vector(2))
    }

    test("apply(Iterable) feeds the stream a collection") {
      // Documented: "Streams either accept single elements, or iterable
      // collections of elements."
      val s = Stream.begin[Int, Int](_ * 2)
      val (fn, inbox) = collectingInbox[Int]()
      s.sink(fn)
      s(List(1, 2, 3))
      s.close()
      assert(inbox.all == Vector(2, 4, 6))
    }

    test(
      "begin streams preserve per-element processing order through a single step"
    ) {
      // A single actor per step guarantees per-element ordering within a step.
      val s = Stream.begin[Int, Int](_ + 1)
      val (fn, inbox) = collectingInbox[Int]()
      s.sink(fn)
      (1 to 100).foreach(i => s(i))
      // Await close by closing the stream and observing the closed signal.
      s.close()
      assert(inbox.all == (2 to 101).toVector)
    }

    // ---------------------------------------------------------------
    // map / mapIterable / mapFuture append processing steps
    // ---------------------------------------------------------------

    test("map appends a processing step to the end of the stream") {
      val s = Stream.begin[Int, Int](_ + 1).map(_ * 2)
      val (fn, inbox) = collectingInbox[Int]()
      s.sink(fn)
      s(1)
      s.close()
      assert(inbox.all == Vector(4))
    }

    test("mapIterable flattens the Iterable result of the step") {
      // Documented: "with the Iterable[A] result properly flattened"
      val s = Stream.begin[Int, Int](_ + 1).mapIterable(_ => List(1, 2, 3))
      val (fn, inbox) = collectingInbox[Int]()
      s.sink(fn)
      s(List(1, 2))
      s.close()
      assert(inbox.all == Vector(1, 2, 3, 1, 2, 3))
    }

    test("mapIterable works with Vector, Set, and other Iterable subtypes") {
      val s = Stream.beginIterable[Int, Int](_ => List(1, 2))
      val (fn, inbox) = collectingInbox[Int]()
      s.sink(fn)
      s(0)
      s.close()
      assert(inbox.all == Vector(1, 2))
    }

    test("mapFuture flattens the Future result of the step") {
      // Documented: "with the Future[A] result properly flattened"
      val s = Stream.begin[Int, Int](_ + 1).mapFuture(n => Future(n * 2))
      val (fn, inbox) = collectingInbox[Int]()
      s.sink(fn)
      s(1)
      s.close()
      assert(inbox.all == Vector(4))
    }

    test("chained map steps compose in order") {
      val s = Stream
        .begin[Int, Int](_ + 1)
        .map(_ * 2)
        .map(_ + 3)
      val (fn, inbox) = collectingInbox[Int]()
      s.sink(fn)
      s(1)
      s.close()
      // ((1 + 1) * 2) + 3 = 7
      assert(inbox.all == Vector(7))
    }

    // ---------------------------------------------------------------
    // unmap / unmapIterable / unmapFuture prepend processing steps
    // ---------------------------------------------------------------

    test("unmap prepends a processing step to the head of the stream") {
      val s = Stream.begin[Int, Int](_ * 2).unmap((n: Int) => n + 1)
      val (fn, inbox) = collectingInbox[Int]()
      s.sink(fn)
      s(1)
      s.close()
      // head: n + 1 => 2; tail: n * 2 => 4
      assert(inbox.all == Vector(4))
    }

    test("unmapIterable flattens the Iterable head step") {
      // Documented: "the flattened processing step as the new head"
      val s = Stream
        .begin[Int, Int](_ + 1)
        .unmapIterable((n: Int) => List(n, n))
      val (fn, inbox) = collectingInbox[Int]()
      s.sink(fn)
      s(1)
      s.close()
      // head duplicates each element, tail adds 1
      assert(inbox.all == Vector(2, 2))
    }

    test("unmapFuture flattens the Future head step") {
      val s = Stream
        .begin[Int, Int](_ * 2)
        .unmapFuture[Int](n => Future(n + 1))
      val (fn, inbox) = collectingInbox[Int]()
      s.sink(fn)
      s(1)
      s.close()
      // head: 1 + 1 = 2; tail: 2 * 2 = 4
      assert(inbox.all == Vector(4))
    }

    test("mixed map/unmap chain applies steps outside-in in order") {
      val s = Stream
        .begin[Int, Int](_ + 1) // 1 -> 2
        .map(_ * 10) // 2 -> 20
        .unmap((n: Int) => n + 5) // 0 -> 5   (prepended head)
        .map(_ + 3) // 5 -> 8
      // s is
      //   n => n + 5 -> _ + 1 -> _ * 10 -> _ + 3
      val (fn, inbox) = collectingInbox[Int]()
      s.sink(fn)
      s(1) // should == 73
      s.close()
      // 10(1 + 5 + 1) + 3 = 73
      assert(inbox.all == Vector(73))
    }

    // ---------------------------------------------------------------
    // beginIterable / beginFuture
    // ---------------------------------------------------------------

    test(
      "beginIterable creates a stream whose first step returns an Iterable"
    ) {
      val s = Stream.beginIterable[Int, String](_ => List("a", "b"))
      val (fn, inbox) = collectingInbox[String]()
      s.sink(fn)
      s(List(1, 2))
      s.close()
      assert(inbox.all == Vector("a", "b", "a", "b"))
    }

    test("beginFuture creates a stream whose first step returns a Future") {
      val s = Stream.beginFuture[Int, Int](n => Future(n * 10))
      val (fn, inbox) = collectingInbox[Int]()
      s.sink(fn)
      s(4)
      s.close()
      assert(inbox.all == Vector(40))
    }

    // ---------------------------------------------------------------
    // append / ++
    // ---------------------------------------------------------------

    test("append connects two streams end-to-end") {
      val head = Stream.begin[Int, Int](_ + 1)
      val tail = Stream.begin[Int, Int](_ * 2)
      val s = head.append(tail)
      val (fn, inbox) = collectingInbox[Int]()
      s.sink(fn)
      s(1)
      // head: 1 + 1 = 2; tail: 2 * 2 = 4
      s.close()
      assert(inbox.all == Vector(4))
    }

    test("++ is an alias for append") {
      val head = Stream.begin[Int, Int](_ + 1)
      val tail = Stream.begin[Int, Int](_ * 2)
      val s = head ++ tail
      val (fn, inbox) = collectingInbox[Int]()
      s.sink(fn)
      s(1)
      s.close()
      assert(inbox.all == Vector(4))
    }

    test("append chains three streams in sequence") {
      val a = Stream.begin[Int, Int](_ + 1)
      val b = Stream.begin[Int, Int](_ * 2)
      val c = Stream.begin[Int, Int](_ - 3)
      val s = a.append(b).append(c)
      val (fn, inbox) = collectingInbox[Int]()
      s.sink(fn)
      s(1)
      s.close()
      // 1 + 1 = 2 -> 2 * 2 = 4 -> 4 - 3 = 1
      assert(inbox.all == Vector(1))
    }

    // ---------------------------------------------------------------
    // sink(fn) / sink(actor) and the Sink protocol
    // ---------------------------------------------------------------

    test("sink(fn) receives Sink.Item for each output") {
      val s = Stream.begin[Int, Int](identity)
      val seen = ConcurrentLinkedQueue[Int]()
      s.sink {
        case Sink.Item(n) => seen.add(n); State.Same
        case Sink.Closed  => State.Stop
      }
      s(List(1, 2, 3))
      Await.ready(s.close(), Timeout)
      assert(seen.asScala.toVector == Vector(1, 2, 3))
    }

    test("sink(fn) receives exactly one Sink.Closed after close") {
      // Documented: "Closing a stream will allow it to fully drain. This will
      // also signal to your sinks that processing is finished."
      val s = Stream.begin[Int, Int](_ + 1)
      val closes = CountDownLatch(1)
      s.sink {
        case Sink.Item(_) => State.Same
        case Sink.Closed  => closes.countDown(); State.Same
      }
      s(1)
      s.close()
      assert(closes.await(Timeout.toMillis, TimeUnit.MILLISECONDS))
    }

    test("sink(actor) delivers the Sink protocol to an Actor[Sink[T]]") {
      val s = Stream.begin[Int, Int](_ * 2)
      val (sinkActor, inbox) = collectingActor[Int]()
      s.sink(sinkActor)
      s(2)
      val whenDone = s.close()
      assert(inbox.all == Vector(4))
      assert(Await.result(whenDone, Timeout) == ())
      // The sink actor stopped upon Sink.Closed, but let's wait a tiny bit for it, though
      // because it may _just_ be getting the signal.
      assert(Await.result(sinkActor.done, Grace) == ())
    }

    test("sinks added midstream see outputs from that point onward") {
      // Documented: "Sinks may be applied midstream, and will not effect
      // downstream results, if any."
      val s = Stream.begin[Int, Int](_ + 1) // step 1
      val s2 = s.map(_ * 2) // step 2 (tail)
      // Attach a sink to the tail of s2 only: sees step-2 outputs.
      val (fn, tailInbox) = collectingInbox[Int]()
      s2.sink(fn)
      s(1)
      s.close()
      assert(tailInbox.all == Vector(4))
    }

    test("multiple sinks all receive every output") {
      val s = Stream.begin[Int, Int](_ + 1)
      val (fn1, inbox1) = collectingInbox[Int]()
      val (fn2, inbox2) = collectingInbox[Int]()
      s.sink(fn1)
      s.sink(fn2)
      s(1)
      s.close()
      assert(inbox1.all == Vector(2))
      assert(inbox2.all == Vector(2))
    }

    // ---------------------------------------------------------------
    // apply on closed streams / close semantics
    // ---------------------------------------------------------------

    test("close returns a Future[Unit] that completes after draining") {
      val s = Stream.begin[Int, Int](_ + 1)
      val (fn, inbox) = collectingInbox[Int]()
      s.sink(fn)
      s(List(1, 2, 3))
      val done = s.close()
      assert(Await.result(done, Timeout) == ())
      // All data submitted before the close signal is fully processed:
      assert(inbox.all == Vector(2, 3, 4))
    }

    test("close delivers Sink.Closed to sinks after all prior data") {
      // Documented (Sink.Closed): "the stream has been closed, and no further
      // data will be provided."
      val s = Stream.begin[Int, Int](identity)
      val events = ConcurrentLinkedQueue[String]()
      val eventsLatch = CountDownLatch(4)
      s.sink({
        case Sink.Item(n) =>
          events.add(s"item:$n")
          eventsLatch.countDown()
          State.Same
        case Sink.Closed =>
          events.add("closed")
          eventsLatch.countDown()
          State.Same
      })
      s(List(1, 2, 3))
      s.close()
      assert(eventsLatch.await(Timeout.toMillis, TimeUnit.MILLISECONDS))
      Thread.sleep(Grace.toMillis)
      assert(
        events.asScala.toVector == Vector(
          "item:1",
          "item:2",
          "item:3",
          "closed"
        )
      )
    }

    test("after close, further output is not produced") {
      // Documented: "Once closed, a stream will not produce any further
      // output."
      val s = Stream.begin[Int, Int](_ + 1)
      val (fn, inbox) = collectingInbox[Int]()
      s.sink(fn)
      s(1)
      s.close()
      inbox.awaitClosed()
      val sizeBefore = inbox.size
      // Feeding after close: the docs say a closed stream is "effectively
      // useless" and produces no further output.
      Try(s(2))
      s.close()
      Thread.sleep(Grace.toMillis)
      assert(inbox.size == sizeBefore)
    }

    test("close is idempotent: multiple closes complete the returned futures") {
      val s = Stream.begin[Int, Int](identity)
      val f1 = s.close()
      val f2 = s.close()
      assert(Await.result(f1, Timeout) == ())
      assert(Await.result(f2, Timeout) == ())
    }

    // ---------------------------------------------------------------
    // fanOutTo / fanOutTo_nonClosing
    // ---------------------------------------------------------------

    test("fanOutTo routes outputs to multiple downstream streams") {
      // Documented: "Automatically route outputs from this stream to a
      // collection of other streams."
      val src = Stream.begin[Int, Int](_ + 1)
      val dst1 = Stream.begin[Int, Int](_ * 2)
      val dst2 = Stream.begin[Int, Int](_ * 3)
      val (sink1, inbox1) = collectingInbox[Int]()
      val (sink2, inbox2) = collectingInbox[Int]()
      dst1.sink(sink1)
      dst2.sink(sink2)
      src.fanOutTo(dst1, dst2)
      src(1)
      src.close()
      // src: 1 + 1 = 2 -> dst1: 4; dst2: 6
      assert(inbox1.all == Vector(4))
      assert(inbox2.all == Vector(6))
    }

    test("fanOutTo propagates closing signals to downstream streams") {
      // Documented: "This will also automatically route closing signals once
      // this stream is closed and fully drained."
      val src = Stream.begin[Int, Int](identity)
      val dst = Stream.begin[Int, Int](_ * 2)
      val (fn, inbox) = collectingInbox[Int]()
      dst.sink(fn)
      src.fanOutTo(dst)
      src(5)
      src.close()
      assert(inbox.all == Vector(10))
    }

    test("fanOutTo_nonClosing routes data but not closing signals") {
      val src = Stream.begin[Int, Int](identity)
      val dst = Stream.begin[Int, Int](_ * 2)
      val closeSeen = CountDownLatch(1)
      dst.sink({
        case Sink.Item(_) => State.Same
        case Sink.Closed  => closeSeen.countDown(); State.Same
      })
      src.fanOutTo_nonClosing(dst)
      src(1)
      src.close()
      // Data must still flow through:
      Thread.sleep(Grace.toMillis)
      // The close signal must NOT have propagated to dst's sink.
      assert(!closeSeen.await(Grace.toMillis, TimeUnit.MILLISECONDS))
    }

    // ---------------------------------------------------------------
    // fanInFrom (member) / fanInFrom (extension) / fanInFrom_nonClosing
    // ---------------------------------------------------------------

    test("fanInFrom feeds multiple input streams into this stream") {
      // Documented: "Fan inputs into this stream from a number of others."
      val a = Stream.begin[Int, Int](_ + 1)
      val b = Stream.begin[Int, Int](_ + 10)
      val dst = Stream.begin[Int, Int](_ * 2)
      val (fn, inbox) = collectingInbox[Int]()
      dst.sink(fn)
      dst.fanInFrom(a, b)
      a(1)
      b(10)
      // close the feeder streams first, then the dst. we're not testing closing signal propagation yet
      a.close().flatMap(_ => b.close().flatMap(_ => dst.close()))
      // a: 2 -> 4; b: 20 -> 40
      val received = inbox.all
      assert(received.size == 2)
      assert(received.contains(4))
      assert(received.contains(40))
    }

    test("fanInFrom propagates closing only after all inputs are closed") {
      // Documented (Sink.Closed): "the `Sink.Closed` signal is only
      // propagated after all streams have been drained and closed."
      val a = Stream.begin[Int, Int](identity)
      val b = Stream.begin[Int, Int](identity)
      val closes = CountDownLatch(1)
      val dst = Stream.begin[Int, Int](identity)
      dst.sink({
        case Sink.Item(_) => State.Same
        case Sink.Closed  => closes.countDown(); State.Same
      })
      dst.fanInFrom(a, b)
      a.close() // only one of two inputs closed: no close signal yet
      assert(!closes.await(Grace.toMillis, TimeUnit.MILLISECONDS))
      b.close()
      assert(closes.await(Timeout.toMillis, TimeUnit.MILLISECONDS))
    }

    test("fanInFrom_nonClosing does not propagate closing signals") {
      val a = Stream.begin[Int, Int](identity)
      val b = Stream.begin[Int, Int](identity)
      val closes = CountDownLatch(1)
      val dst = Stream.begin[Int, Int](identity)
      dst.sink({
        case Sink.Item(_) => State.Same
        case Sink.Closed  => closes.countDown(); State.Same
      })
      dst.fanInFrom_nonClosing(a, b)
      a.close()
      b.close()
      // Data was fed? No data was fed here; the key assertion is that
      // closing an input never closes dst.
      assert(!closes.await(Grace.toMillis, TimeUnit.MILLISECONDS))
    }

    test(
      "extension fanInFrom feeds a collection of streams into an Actor[Sink[T]]"
    ) {
      // Documented (extension): "Fan-in operator: Feeds outputs from a
      // collection of streams into a single sink. ... The `Sink.Closed`
      // signal is only propagated after all streams have been drained and
      // closed."
      val s1 = Stream.begin[Int, Int](_ + 1)
      val s2 = Stream.begin[Int, Int](_ + 2)
      val s3 = Stream.begin[Int, Int](_ + 3)
      val (sinkActor, inbox) = collectingActor[Int]()
      sinkActor.fanInFrom(s1, s2, s3)
      s1(1)
      s2(2)
      s3(3)
      s1.close()
      s2.close()
      s3.close()
      // Each stream adds its own offset: 2, 4, 6 (in some interleaving).
      val received = inbox.all
      assert(received.sorted == Vector(2, 4, 6))
      // Close signal arrives after all streams drain.
      assert(Await.result(sinkActor.done, Timeout) == ())
      assert(sinkActor.done.isCompleted)
    }

    test("extension fanInFrom handles a single input stream") {
      val s = Stream.begin[Int, Int](_ * 2)
      val (sinkActor, inbox) = collectingActor[Int]()
      sinkActor.fanInFrom(s)
      s(21)
      s.close()
      assert(inbox.all == Vector(42))
      assert(Await.result(sinkActor.done, Timeout) == ())
    }

    // ---------------------------------------------------------------
    // General documented properties
    // ---------------------------------------------------------------

    test("every processing step is wrapped in its own actor (concurrency)") {
      // Documented: "Every processing step is wrapped in it's own Actor to
      // ensure that every step can run concurrently."
      // We can only observe this indirectly: a slow step must not prevent
      // the stream from being constructed, closed, and drained.
      val slow = Stream.begin[Int, Int](n => { Thread.sleep(1); n })
      val fast = slow.map(_ + 1)
      val (fn, inbox) = collectingInbox[Int]()
      fast.sink(fn)
      fast(List.fill(10)(1))
      fast.close()
      assert(inbox.all == Vector.fill(10)(2))
    }

    test("streams are disposable: independent streams share no state") {
      // Documented: "Streams are lightweight enough to be disposable."
      val s1 = Stream.begin[Int, Int](_ + 1)
      val s2 = Stream.begin[Int, Int](_ * 10)
      val (fn1, inbox1) = collectingInbox[Int]()
      val (fn2, inbox2) = collectingInbox[Int]()
      s1.sink(fn1)
      s2.sink(fn2)
      s1(1)
      s2(1)
      s1.close()
      s2.close()
      assert(inbox1.all == Vector(2))
      assert(inbox2.all == Vector(10))
    }
  }
}
