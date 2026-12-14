package theater

import utest._

import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.{Try, Success, Failure}
import java.util.concurrent.{
  ConcurrentLinkedQueue,
  CountDownLatch,
  Executors,
  TimeUnit
}
import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}

object ActorSuite extends TestSuite {
  given ec: ExecutionContext = ExecutionContext.fromExecutorService(
    Executors.newFixedThreadPool(4)
  )

  private val Timeout = 5.seconds
  private val Grace = 200.millis

  private class Boom extends Exception("boom")
  private class Unrelated extends Exception("unrelated")
  private class TimeoutExceeded(module: String)
      extends Exception(s"$module: await timeout exceeded")

  private final case class Ask(n: Int, reply: Actor[Int])

  private class RecordingEC(inner: ExecutionContext) extends ExecutionContext {
    private val q = ConcurrentLinkedQueue[Throwable]()

    def failures: Vector[Throwable] =
      q.asScala.toVector

    def execute(r: Runnable): Unit =
      inner.execute(r)

    def reportFailure(t: Throwable): Unit = {
      q.add(t)
      inner.reportFailure(t)
    }
  }

  private def parallel(tasks: Seq[() => Unit]): Unit = {
    val gate = CountDownLatch(1)
    val done = CountDownLatch(tasks.size)
    tasks.foreach { task =>
      val t = Thread(() => {
        gate.await(Timeout.toMillis, TimeUnit.MILLISECONDS)
        task()
        done.countDown()
      })
      t.setDaemon(true)
      t.start()
    }
    gate.countDown()
    assert(done.await(Timeout.toMillis, TimeUnit.MILLISECONDS))
  }

  private class Ticker(expected: Int) {
    private val latch = CountDownLatch(expected)
    def tick(): Unit = latch.countDown()
    def awaitAll(): Unit =
      if !latch.await(Timeout.toMillis, TimeUnit.MILLISECONDS) then
        throw TimeoutExceeded("Ticker")
  }

  private class Inbox[A](capacity: Int) {
    private val q = ConcurrentLinkedQueue[A]()
    private val ticker = Ticker(capacity)

    def put(a: A): Unit = {
      q.add(a)
      ticker.tick()
    }

    def all: Vector[A] = {
      ticker.awaitAll()
      q.asScala.toVector
    }

    def size: Int = q.size()
  }

  private def concurrently(n: Int)(body: => Unit): Unit = {
    val gate = CountDownLatch(1)
    val done = CountDownLatch(n)

    (1 to n).foreach { _ =>
      val t = Thread { () =>
        gate.await(Timeout.toMillis, TimeUnit.MILLISECONDS)
        body
        done.countDown()
      }
      t.setDaemon(true)
      t.start()
    }

    gate.countDown()
    if !done.await(Timeout.toMillis, TimeUnit.MILLISECONDS) then
      throw TimeoutExceeded("concurrently(n)(body)")
  }

  def tests = TestSuite {
    test("handles a single message") {
      val seen = Promise[Int]()

      val a = Actor.start[Int] { mesg =>
        if !seen.isCompleted then seen.success(mesg)
        State.Same
      }

      a ! 42
      assert(Await.result(seen.future, Timeout) == 42)
    }

    test("handles messages in sent order") {
      val inbox = Inbox[Int](100)
      val a = Actor.start[Int] { mesg => inbox.put(mesg); State.Same }

      (1 to 100).foreach(a ! _)
      assert(inbox.all == (1 to 100).toVector)
    }

    test("State.Same needs no cast to any type T") {
      def same[T]: State[T] = State.Same
      def next[T](t: T): State[T] = State.Next(_ => State.Same)

      assert(same[Int] == same[String])
      assert(next(1) != State.Same)

      val ints: State[Int] = State.Same
      val strs: State[String] = State.Next(_ => State.Same)
      val nested: State[State[Int]] = State.Next(_ => State.Same)
      assert(ints == State.Same)
      assert(strs != null)
      assert(nested != null)
    }

    test(
      "State.Stop stops the actor: done completes and later messages are ignored"
    ) {
      // Documented: "A stopped actor no longer processes messages, will no
      // longer put messages into it's mailbox, and `Actor[T].done` completes."
      val inbox = Inbox[Int](1)
      val stopObserved = Promise[Boolean]()
      val stopped = new java.util.concurrent.atomic.AtomicBoolean(false)

      val a = Actor.start[Int] { mesg =>
        if stopped.get() then
          if !stopObserved.isCompleted then stopObserved.success(false)
          State.Same
        else {
          inbox.put(mesg)
          stopped.set(true)
          State.Stop
        }
      }

      assert(!a.done.isCompleted)
      a ! 1
      assert(Await.result(a.done, Timeout) == ())
      assert(a.done.isCompleted)
      // Messages sent to a stopped actor are dropped, not processed normally.
      (2 to 10).foreach(m => a ! m)
      assert(Try(Await.result(stopObserved.future, Grace)).isFailure)
      assert(inbox.all == Vector(1))
    }

    test("State.Next replaces the process for every later message") {
      val oldProc = AtomicInteger()
      val newProc = AtomicInteger()
      val primed = AtomicInteger()
      val ready = CountDownLatch(1)
      val inbox = Inbox[Int](2)

      val a = Actor.start[Int] { _ =>
        oldProc.incrementAndGet()
        if primed.compareAndSet(0, 1) then ready.countDown()
        State.Next { mesg =>
          newProc.incrementAndGet()
          inbox.put(mesg)
          State.Same
        }
      }

      a ! 1
      assert(ready.await(Timeout.toMillis, TimeUnit.MILLISECONDS))
      assert(oldProc.get == 1)
      oldProc.set(0)

      a ! 2
      a ! 3
      assert(inbox.all == Vector(2, 3))
      assert(oldProc.get == 0)
      assert(newProc.get == 2)
    }

    test("never handles two messages concurrently") {
      val inFlight = AtomicInteger()
      val violations = AtomicInteger()
      val ticker = Ticker(200)

      val a = Actor.start[Int] { _ =>
        if inFlight.incrementAndGet() != 1 then violations.incrementAndGet()
        Thread.sleep(1)
        inFlight.decrementAndGet()
        ticker.tick()
        State.Same
      }

      concurrently(4) {
        (1 to 50).foreach(_ => a ! 1)
      }

      ticker.awaitAll()
      assert(violations.get == 0)
      assert(inFlight.get == 0)
    }

    test("loses no message under concurrent sends") {
      val perSender = 500
      val senders = 4
      val inbox = Inbox[Int](perSender * senders)
      val a = Actor.start[Int] { mesg => inbox.put(mesg); State.Same }

      concurrently(senders) {
        (1 to perSender).foreach(i => a ! i)
      }

      val received = inbox.all
      val groups = received.groupBy(v => v)

      // everything received OK
      assert(received.length == perSender * senders)

      // nothing duplicated
      assert(groups.size == perSender)
      assert(groups.toVector.forall { case (k, vs) =>
        vs.length == senders
      })
    }

    test("actors do not share state") {
      val inboxA = Inbox[Int](1)
      val inboxB = Inbox[Int](3)
      val counter = {
        val n = AtomicInteger()
        Actor.start[Int] { msg =>
          val seen = n.incrementAndGet()
          if (msg == 1) inboxA.put(seen) else inboxB.put(seen)
          State.Same
        }
      }
      val b = Actor.start[Int] { msg => inboxB.put(msg); State.Same }

      (1 to 3).foreach(m => counter ! m)
      (1 to 3).foreach(m => b ! m)

      assert(inboxA.all == Vector(1))
      assert(inboxB.all == Vector(2, 3, 1, 2, 3))
    }

    test(
      "onError returning State.Same drops the message and keeps the actor alive"
    ) {
      val inbox = Inbox[Int](3)
      val a = Actor.startSupervised[Int](
        proc = { mesg =>
          if mesg % 2 == 1 then throw new Boom
          inbox.put(mesg)
          State.Same
        },
        onError = { case _: Boom =>
          State.Same
        }
      )

      (1 to 6).foreach(m => a ! m)
      assert(inbox.all == Vector(2, 4, 6))
    }

    test("Actor.start keeps the actor running when proc throws") {
      val inbox = Inbox[Int](3)
      val a = Actor.start[Int] { mesg =>
        if mesg % 2 == 1 then throw new Boom
        inbox.put(mesg)
        State.Same
      }

      (1 to 6).foreach(m => a ! m)
      assert(inbox.all == Vector(2, 4, 6))
    }

    test("Actor.start reports unhandled exceptions via ec.reportFailure") {
      // Documented: "All unhandled errors thrown will be reported via
      // `ec.reportFailure(cause: Throwable)` as ActorMalfunctions."
      given rec: RecordingEC = RecordingEC(ec)
      val inbox = Inbox[Int](3)
      val a = Actor.start[Int] { mesg =>
        if mesg % 2 == 1 then throw new Boom
        inbox.put(mesg)
        State.Same
      }

      (1 to 6).foreach(m => a ! m)
      assert(inbox.all == Vector(2, 4, 6))
      assert(rec.failures.size == 3)
      assert(rec.failures.forall {
        case mf: ActorMalfunction[?] => mf.cause.isInstanceOf[Boom]
        case _                       => false
      })
    }

    test(
      "ActorMalfunction carries the dropped message, the actor, and the cause"
    ) {
      val mf = ActorMalfunction[Int](1, null, new Boom)
      assert(mf.mesg == 1)
      assert(mf.cause.isInstanceOf[Boom])
      assert(mf.getCause().isInstanceOf[Boom])
    }

    test("an onError whose pattern does not match leaves the actor running") {
      val got = Promise[Int]()
      val a = Actor.startSupervised(
        proc = {
          case 1      => throw new Boom
          case n: Int => got.success(n); State.Same
        },
        onError = { case (_, _, _: Unrelated) =>
          State.Same
        }
      )

      a ! 1
      a ! 2

      assert(Await.result(got.future, Timeout) == 2)
    }

    test("! does not block the sender on processing") {
      val release = CountDownLatch(1)
      val a = Actor.start[Unit] { _ => release.await(); State.Same }

      val started = System.nanoTime()
      (1 to 100).foreach(_ => a ! ())
      val elapsed = System.nanoTime() - started

      release.countDown()
      assert(elapsed < TimeUnit.MILLISECONDS.toNanos(500))
    }

    test("ask will wait for the reply") {
      val a = Actor.start[Ask] { case Ask(n, sender) =>
        sender ! n * 2; State.Same
      }

      assert(Await.result(a.ask(reply => Ask(21, reply)), Timeout) == 42)
    }

    test("ask will complete only once; later replies are ignored") {
      val a = Actor.start[Ask] { case Ask(n, sender) =>
        sender ! n * 2
        sender ! n * 3
        sender ! n * 4
        State.Same
      }

      assert(Await.result(a.ask(reply => Ask(21, reply)), Timeout) == 42)
    }

    test("ask never completes when the actor never replies") {
      val a = Actor.start[Int](_ => State.Same)
      val reply = a.ask((_: Actor[String]) => 1)
      assert(Try(Await.result(reply, Timeout)).isFailure)
    }

    test(
      "a throwing onError is reported, non-fatal, and masks the original exception"
    ) {
      given rec: RecordingEC = RecordingEC(ec)
      val inbox = Inbox[Int](3)

      val a = Actor.startSupervised[Int](
        proc = { msg =>
          if msg % 2 == 1 then throw new Boom
          inbox.put(msg)
          State.Same
        },
        onError = { _ => throw new Unrelated }
      )

      (1 to 6).foreach(m => a ! m)
      assert(inbox.all == Vector(2, 4, 6))
      assert(
        rec.failures.map(_.getCause.getMessage) == Vector.fill(3)("unrelated")
      )
    }

    test(
      "startSupervised's onError receives a tuple of mesg, actor, and cause"
    ) {
      // Documented: "These contain the dropped message, the erring actor
      // instance, and the thrown exception itself."
      val seen = Promise[(Int, Actor[Int], Throwable)]()
      val inbox = Inbox[Int](1)
      val a = Actor.startSupervised[Int](
        proc = { mesg =>
          if mesg % 2 == 1 then throw new Boom
          inbox.put(mesg)
          State.Same
        },
        onError = { mf =>
          if !seen.isCompleted then seen.success(mf)
          State.Same
        }
      )

      a ! 1
      val (mesg, actor, exn) = Await.result(seen.future, Timeout)
      assert(mesg == 1)
      assert(exn.isInstanceOf[Boom])
      assert(actor eq a)
      // The actor keeps running after recovery.
      a ! 2
      assert(inbox.all == Vector(2))
    }

    test("onError returning State.Next swaps in a new processor") {
      val inbox = Inbox[Int](2)
      val a = Actor.startSupervised[Int](
        proc = { mesg =>
          if mesg == 1 then throw new Boom
          inbox.put(mesg)
          State.Same
        },
        onError = { _ =>
          State.Next { mesg =>
            inbox.put(mesg * 10)
            State.Same
          }
        }
      )

      a ! 1
      a ! 2
      a ! 3
      // Only the swapped-in processor's output lands in the inbox.
      assert(inbox.all == Vector(20, 30))
    }

    test(
      "GAP: an ExecutionContext that throws from reportFailure kills the actor"
    ) {
      val rec = RecordingEC(ec)
      given killer: ExecutionContext = new ExecutionContext {
        def execute(r: Runnable): Unit = ec.execute(r)
        def reportFailure(t: Throwable): Unit =
          throw new IllegalStateException("ec is broken")
      }
      val inbox = Inbox[Int](1)
      val a = Actor.start[Int] { msg =>
        if (msg == 1) throw new Boom else { inbox.put(msg); State.Same }
      }

      a ! 1
      a ! 2
      Thread.sleep(100)
      // The docs for Actor.start say unhandled exceptions are reported and
      // Actor.start "swallows" them (the implementation restores the previous
      // process state rather than killing the actor). This asserts the actor
      // survives a broken ExecutionContext's reportFailure.
      assert(inbox.size == 1)
    }
  }
}
