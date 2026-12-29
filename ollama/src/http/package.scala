package ollama.http

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.net.http.HttpResponse.BodyHandlers
import java.nio.charset.StandardCharsets.UTF_8
import java.time.Duration
import java.util.concurrent.{Executors}

import scala.util.{Try, Success, Failure}
import scala.concurrent.{ExecutionContext, Future}
import scala.jdk.FutureConverters, FutureConverters.given, FutureConverters.*

import upickle.default.*
import java.net.http.HttpRequest.BodyPublishers
import java.util.concurrent.ThreadFactory
import scala.util.control.NonFatal

sealed abstract class Error(message: String, cause: Throwable)
    extends Exception(s"${message} caused by ${cause}"):
  override def getCause(): Throwable = cause

final case class TransportError(message: String, cause: Throwable)
    extends Error(message, cause)

final case class ServiceError[E](code: Int, raw: String, decoded: E)
    extends Error(s"RestError: ${raw}", null)

final case class ErrorWithMalformedBody(code: Int, raw: String, cause: Throwable)
    extends Error(s"HttpError: ${raw}", cause)

final case class MalformedBody(raw: String, cause: Throwable)
    extends Error(s"MalformedBody", cause)

private val demonThreads: ThreadFactory = (r: Runnable) =>
  val t = Thread(r)
  t.setDaemon(true)
  t

given httpClient: HttpClient =
  HttpClient.newBuilder()
    .connectTimeout(Duration.ofSeconds(5))
    .executor(Executors.newFixedThreadPool(2, demonThreads))
    .build()


private def classify[Error: Reader, Result: Reader](
    resp: HttpResponse[String]
): Try[Result] =
  val raw = if resp.body().nonEmpty then resp.body() else "null"
  val code = resp.statusCode()
  if code / 100 == 2 then
    Try(read[Result](raw))
      .recoverWith:
        case exn => Failure(MalformedBody(raw, exn))
  else
    Try(read[Error](raw))
      .recoverWith:
        case exn => Failure(ErrorWithMalformedBody(code, raw, exn))
      .flatMap: error =>
        Failure(ServiceError(code, raw, error))

private type Method = "GET" | "PUT" | "POST" | "DELETE"
private def build[Payload: Writer](
    method: Method,
    uri: URI,
    payload: Payload,
    timeout: Duration
): HttpRequest =
  HttpRequest.newBuilder(uri)
    .timeout(timeout)
    .header("Content-Type", "application/json")
    .header("Accept", "application/json")
    .method(method, BodyPublishers.ofString(write(payload), UTF_8))
    .build()

private def build(
    method: Method,
    uri: URI,
    timeout: Duration
): HttpRequest =
  HttpRequest.newBuilder(uri)
    .timeout(timeout)
    .header("Accept", "application/json")
    .method(method, BodyPublishers.noBody())
    .build()

private def send[Error: Reader, Result: Reader](
    req: HttpRequest,
)(using 
    client: HttpClient,
    exc: ExecutionContext
): Future[Result] =
  Future.successful(client)
    .flatMap(_.sendAsync(req, BodyHandlers.ofString()).asScala)
    .recoverWith:
      case exn => Future.failed(TransportError("In transit", exn))
    .flatMap: response =>
      Future.fromTry(classify[Error, Result](response))

def get[Error: Reader, Result: Reader](uri: URI)(using HttpClient, ExecutionContext): Future[Result] =
  send[Error, Result](
    build("GET", uri, Duration.ofSeconds(120))
  )

def put[Error: Reader, Result: Reader, Payload: Writer](
    uri: URI,
    payload: Payload
)(using
    HttpClient,
    ExecutionContext 
): Future[Result] =
  send[Error, Result](
    build("GET", uri, payload, Duration.ofSeconds(120))
  )

def post[Error: Reader, Result: Reader, Payload: Writer](
    uri: URI,
    payload: Payload
)(using 
    HttpClient,
    ExecutionContext
): Future[Result] =
  send[Error, Result](
    build("GET", uri, payload, Duration.ofSeconds(120))
  )

def delete[Error: Reader, Result: Reader, Payload: Writer](
    uri: URI,
    payload: Payload
)(using
    HttpClient,
    ExecutionContext
): Future[Result] =
  send[Error, Result](
    build("DELETE", uri, payload, Duration.ofSeconds(120))
  )
