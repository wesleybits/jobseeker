package theater

import scala.concurrent.{Future, ExecutionContext, Promise}
import scala.util.{Try, Success, Failure}
import java.util.concurrent.atomic.AtomicBoolean

/** THE actor receiver function. You define these. Actors are typed, so Scala
  * can make sure the right actors are always receiving messages in their proper
  * protocols.
  */
type ActorFunction[T] = T => State[T]

/** Error handler for your actors.
  */
type ActorErrorRecovery[T] = PartialFunction[(T, Actor[T], Throwable), State[T]]

/** Actor state transitions. Stateful actors are expected to be written as state
  * machines, so this enum models these transitions in a declarative way.
  *
  * There is no backtracking available in the current version.
  *
  * T is contravarient, as this models
  */
enum State[-T] {

  /** Indicates no state change; a valid loop back to the current ActorFunction.
    */
  case Same extends State[Any]

  /** Indicates that we shall stop the actor. A stopped actor no longer
    * processes messages, will no longer put messages into it's mailbox, and
    * `Actor[T].done: Future[Unit]` completes.
    */
  case Stop extends State[Any]

  /** Indicated a state change. The new state is an ActorFunction[T] where T is
    * the same input type the current ActorFunction accepts, and the new
    * processor must always evaluate to a State[T]
    *
    * @param proc
    *   The next ActorFunction to use for the next message.
    */
  case Next(proc: ActorFunction[T])
}

/** Actors! You can send your actors messages with `!`. Messaging stopped actors
  * will not cause errors, and will not result in endless spooling of unhandled
  * messages, nor will it cause any of the messages to be processed normally.
  */
sealed trait Actor[T] {

  /** Send the actor a message. Stateful, synchronized, and non-blocking.
    *
    * @param mesg
    *   T
    */
  def !(mesg: T): Unit

  /** Return a future that completes when the actor State.Stops. You can use
    * this to check if a future is completed.
    *
    * It's a Future[Unit], because an actor is not a function, but a function
    * that is endlessly looped for every input. A conceptually endless loop has
    * no return value, but our finite and bounded reality ensures that there are
    * no such things as endless loops. Every computer, eventually, gets turned
    * off forever.
    *
    * This gives us a convenient place to plug code to call when that should
    * occur, if the computer remains powered on long enough to call it.
    *
    * @return
    *   Future[Unit]
    */
  def done: Future[Unit]
}

extension [T](actor: Actor[T]) {

  /** Send a query to an actor, and receive the reply once sent. The query must
    * contain a field for the actor that'll receive the reply.
    *
    * Simple Example:
    * ```scala
    * enum Counter {
    *   case Incr
    *   case GiveValue(receiver: Actor[Int])
    * }
    *
    * object Counter {
    *   private def act(value: Int): ActorFunction[Counter] = {
    *     case Incr =>
    *       State.Next(act(value + 1))
    *
    *     case GiveValue(receiver) =>
    *       receiver ! value
    *       State.Same
    *   }
    *
    *   def start()(using ExecutionContext): Actor[Counter] =
    *     Actor.start(act(0))
    * }
    * ```
    *
    * In REPL:
    * ```
    * > given scala.concurrent.ExecutionContext.Implicits.global
    * > val counter = Counter.start
    * > counter ! Counter.Incr
    * > counter
    *     .ask(receiver => Counter.GiveValue(receiver)) // construct the query with receiver
    *     .foreach(println)                             // return immediately: prompts before printing
    * >
    * 1
    * ```
    *
    * @param U
    * @param mesg
    *   Actor[U] => T
    * @return
    */
  def ask[U](mesg: Actor[U] => T): Future[U] = {
    val promise = Promise[U]()

    val mesgActor = new Actor[U] {
      private val virtProcess = Promise[Unit]()
      def !(mesg: U): Unit = if !promise.isCompleted then {
        promise.success(mesg)
        virtProcess.success(())
      }

      def done: Future[Unit] =
        virtProcess.future
    }

    actor ! mesg(mesgActor)
    promise.future
  }
}

/** All unhandled exceptions are turned into ActorMalfunctions. These contain
  * the dropped message, the erring actor instance, and the thrown exception
  * itself.
  *
  * In order to get your hands on these for any exception that leaks through,
  * please review ExecutionContexts and their `reportFailure(cause: Throwable)`
  * method.
  *
  * @param mesg
  *   The message that caused the error
  * @param actor
  *   The actor that threw
  * @param exn
  *   What was thrown
  */
case class ActorMalfunction[T](
    val mesg: T,
    val actor: Actor[T],
    val cause: Throwable
) extends Exception(s"Unhandled exception thrown for message `$mesg`") {

  /** Get the exception this wraps.
    *
    * @return
    *   Throwable
    */
  override def getCause(): Throwable = cause
}

object Actor {

  /** Create a running actor from an ActorFunction. All unhandled errors thrown
    * will be reported via `ec.reportFailure(cause: Throwable)` as
    * ActorMalfunctions. Please review ExecutionContexts and the
    * `ExecutionContext.reportFailure` in particular in order to get your hands
    * on these as they leak through.
    *
    * @param proc
    *   The message handler function
    * @param ec
    *   An ExecutionContext
    * @return
    *   A running and ready-to-go Actor[T]
    */
  def start[T](proc: ActorFunction[T])(using ec: ExecutionContext): Actor[T] =
    startSupervised(proc, { case (_, _, exn: Throwable) => throw exn })

  /** Create a running actor with a custom exception recovery function.
    *
    * @param proc
    *   The message handler function
    * @param onError
    *   The error recovery function
    * @param ec
    *   An ExecutionContext
    * @return
    *   A running and ready-to-go Actor[T]
    */
  def startSupervised[T](
      proc: ActorFunction[T],
      onError: ActorErrorRecovery[T]
  )(using ec: ExecutionContext): Actor[T] =
    new Actor[T] {
      private var process: Future[ActorFunction[T]] = Future.successful(proc)
      private val finishPromise = Promise[Unit]()
      private val lock = new Object

      def done: Future[Unit] = finishPromise.future

      def !(mesg: T): Unit = lock.synchronized {
        if !finishPromise.isCompleted then
          process = process.map { proc =>
            val result = Try(proc(mesg)).recover {
              case exn: Throwable if onError.isDefinedAt((mesg, this, exn)) =>
                onError((mesg, this, exn))
            }

            result match {
              case Success(State.Same) =>
                proc

              case Success(State.Stop) =>
                if !finishPromise.isCompleted then finishPromise.success(())
                (_ => State.Same)

              case Success(State.Next(nextProc)) =>
                nextProc

              case Failure(exn) =>
                val wrapped = ActorMalfunction(mesg, this, exn)
                Try(ec.reportFailure(wrapped)).recover { case exn: Throwable =>
                  System.err.println(
                    s"Spectacular exception thrown when reporting an ActorMalfunction to in-scope ExecutionContext ${ec.getClass.getSimpleName}"
                  )
                  System.err.println("Exception thrown:")
                  exn.printStackTrace(System.err)
                  System.err.println("ActorMalfunction reported:")
                  wrapped.printStackTrace(System.err)
                  System.err.println(
                    s"Discarding message ${mesg}; restoring actor state..."
                  )
                }
                proc
            }
          }
      }
    }
}
