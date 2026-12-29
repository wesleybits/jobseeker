package ollama.test.fixtures.http

import java.net.{InetSocketAddress, URI}
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.{ConcurrentLinkedQueue, Executors, ExecutorService}
import com.sun.net.httpserver.{HttpExchange, HttpServer, HttpContext}
import java.util.concurrent.atomic.AtomicReference

import scala.util.{Try, Success, Failure}

final case class Request(
    method: Method,
    path: String,
    contentType: Option[String],
    body: String
)

enum Method(val name: String):
  case GET extends Method("GET")
  case PUT extends Method("PUT")
  case POST extends Method("POST")
  case DELETE extends Method("DELETE")
  case HEAD extends Method("HEAD")
  case ORIGIN extends Method("ORIGIN")

  def unapply(req: Request): Option[(String, Request)] =
    if req.method == this then Some((req.path, req)) else None
    

object Method:
  def ofString(name: String): Option[Method] = name.toLowerCase() match
    case "get" => Some(Method.GET)
    case "put" => Some(Method.PUT)
    case "post" => Some(Method.POST)
    case "delete" => Some(Method.DELETE)
    case "head" => Some(Method.HEAD)
    case "origin" => Some(Method.ORIGIN)
    case _ => None

final case class Response(
    status: Int,
    contentType: Option[String] = None,
    body: Array[Byte] = Array.empty
):
  def json(s: String): Response =
    copy(
      contentType = Some("application/json; charset=utf-8"),
      body = s.getBytes(UTF_8)
    )

  def text(s: String): Response =
    copy(
      contentType = Some("text/plain; charset=utf-8"),
      body = s.getBytes(UTF_8)
    )

object Response:
  def ok: Response = Response(200)
  def notFound: Response = Response(404)
  def internalServerError: Response =  Response(500)
  def code(statusCode: Int) = Response(statusCode)

final class FakeHttpServer private (
    server: HttpServer,
    executor: ExecutorService,
    routes: AtomicReference[PartialFunction[Request, Response]],
    requests: ConcurrentLinkedQueue[Request]
):
  def route(moreRoutes: PartialFunction[Request, Response]): FakeHttpServer =
    routes.set(routes.get.orElse(moreRoutes))
    this

  def uriFor(path: String): URI =
    URI.create(s"http://127.0.0.1:${server.getAddress.getPort}$path")

  def pollRequest: Option[Request] =
    Option(requests.poll())

  def stop(): Unit =
    server.stop(0)
    executor.shutdown()

object FakeHttpServer:
  def apply(
    onError: PartialFunction[Throwable, Response],
    onNotFound: PartialFunction[Request, Response]
  ): FakeHttpServer =
    val routes = AtomicReference[PartialFunction[Request, Response]]:
      case Method.ORIGIN("/", _) => Response.ok

    val seen = ConcurrentLinkedQueue[Request]()
    val executor = Executors.newFixedThreadPool(
      4,
      (r: Runnable) =>
        val t = Thread(r)
        t.setDaemon(true)
        t
    )
    val server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 4)

    server.setExecutor(executor)

    server.createContext("/", (exchange: HttpExchange) => 
      val result =
        Try:
          val body = String(exchange.getRequestBody.readAllBytes(), UTF_8)
          val request = Request(
            Method.ofString(exchange.getRequestMethod()).getOrElse(
              throw AssertionError(s"Not a recognized request method: ${exchange.getRequestMethod()}")
            ),
            exchange.getRequestURI.getPath,
            Option(exchange.getRequestHeaders.getFirst("Content-Type")),
            body
          )
          routes.get.orElse(onNotFound)(request)
        .recover(onError)
        .map: response =>
          val contentLength =
            if response.body.isEmpty then -1
            else response.body.length.toLong

          response.contentType.foreach: ct =>
            exchange.getResponseHeaders.set("Content-Type", ct)

          exchange.sendResponseHeaders(response.status, contentLength)

          if response.body.nonEmpty then
            exchange.getResponseBody.write(response.body)

      exchange.close()
      result.get
    )

    server.start()
    new FakeHttpServer(server, executor, routes, seen)

