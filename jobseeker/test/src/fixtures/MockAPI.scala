package jobseeker.fixtures


import java.nio.CharBuffer

package object mockapi:
  import com.sun.net.httpserver.{HttpServer, HttpExchange}
  import java.net.{InetSocketAddress, URI}
  import java.nio.charset.{StandardCharsets => Charset, CharsetEncoder}
  import java.io.{File, InputStream, OutputStream}
  import java.util.concurrent.{Executors, TimeUnit}
  import java.net.URLDecoder

  import scala.jdk.CollectionConverters.*
  import scala.concurrent.{ExecutionContext}
  import scala.util.{Try, Success, Failure}
  import scala.util.matching.Regex

  import upickle.default.{write, Writer}
  import scala.collection.mutable
  import scala.collection.immutable.VectorBuilder

  final case class PathMatcher(regex: Regex, names: Vector[String]):
    def unapply(path: String): Option[Map[String, String]] =
      regex.unapplySeq(path).map: captures =>
        names.zip(captures).collect:
          case (name, value) if value != null => name -> value
        .toMap

  object PathMatcher:
    def compile(pattern: String): PathMatcher =
      val names = VectorBuilder[String]()
      val segments = pattern.stripPrefix("/").split("/", -1).map: segment =>
        if segment == "**" then
          ".*"
        else if segment == "*" then
          "[^/]*"
        else if segment.startsWith("{") && segment.endsWith("}") then
          val name = segment.substring(1, segment.length - 1)
          names += name
          s"(?<$name>[^/]+)"
        else
          java.util.regex.Pattern.quote(segment)
      PathMatcher(segments.mkString("^/", "/", "/?$").r, names.result())

  enum Method(val wireValue: String):
    case DELETE extends Method("DELETE")
    case GET extends Method("GET")
    case ORIGIN extends Method("ORIGIN")
    case PATCH extends Method("PATCH")
    case POST extends Method("POST")
    case PUT extends Method("PUT")

    def apply(pattern: String) =
      MethodMatcher(PathMatcher.compile(pattern), this)
    
  object Method:
    def fromWire(str: String): Option[Method] =
      val normalized = str.toUpperCase()
      Method.values.find(_.wireValue == normalized)

  final case class MethodMatcher(pattern: PathMatcher, method: Method):
    def unapply(req: Request): Option[Map[String, String]] =
      pattern.unapply(req.uri.path).filter(_ => req.method == method)

  case class Uri(text: String, path: String, query: Map[String, String])
  case class Request(uri: Uri, method: Method, headers: Map[String, Vector[String]], body: InputStream)
  case class Response(code: Int, headers: Map[String, String], body: Array[Byte])

  object Response:
    final case class Responder(code: Int, headers: Map[String, String]):
      val basis = Response(code, headers, Array.empty)
      trait ResponseInvocation[MarshalT[_]](contentType: String):
        val typed = basis.copy(headers = headers + ("Content-Type" -> contentType))

        def apply[T](body: T)(using MarshalT[T]): Response

        def text(body: String): Response =
          typed.copy(body = body.getBytes(Charset.UTF_8))

        def source(src: io.Source): Response =
          // UTF-16 doesn't handle higher-order Unicode symbols in single characters
          // so we need to re-assemble surrogate pairs by keeping track of the prior
          // high surrogate character to pair with the following char for correct
          // encoding. If we don't do this, then the output gets mangled.
          // That's why it's not `src.flatMap(_.toString.getBytes()).toArray`
          val encoder = Charset.UTF_8.newEncoder()
          val pendingHighSurrogate = mutable.ArrayBuffer[Char]()
          val bytes: Iterator[Byte] = src.iterator.flatMap: chr =>
            if pendingHighSurrogate.nonEmpty then
              val high = pendingHighSurrogate.head
              pendingHighSurrogate.remove(0)
              encoder.encode(CharBuffer.wrap(Array(high, chr))).array().iterator
            else if Character.isHighSurrogate(chr) then
              pendingHighSurrogate += chr
              Iterator.empty[Byte]
            else
              // in most cases, we can just re-encode the UTF-16 char on it's own
              encoder.encode(CharBuffer.wrap(Array(chr))).array().iterator
          typed.copy(body = bytes.toArray)

        def textFile(path: String): Response =
          source(io.Source.fromFile(path))

        def textResource(path: String, classloader: ClassLoader): Response =
          source(io.Source.fromResource(path, classloader))

      object json extends ResponseInvocation[Writer]("application/json"):
        def apply[T](body: T)(using Writer[T]): Response =
          text(upickle.default.write(body))

    def ok(headers: (String, String)*) = Responder(200, headers.toMap)
    def badRequest(headers: (String, String)*) = Responder(400, headers.toMap)
    def unauthroized(headers: (String, String)*) = Responder(401, headers.toMap)
    def forbidden(headers: (String, String)*) = Responder(403, headers.toMap)
    def notFound(headers: (String, String)*) = Responder(404, headers.toMap)
    def ise(headers: (String, String)*) = Responder(500, headers.toMap)

  type RouteHandler = PartialFunction[Request, Response]

  case class Router(
    onNotFound: RouteHandler,
    onError: (Throwable, Request) => Response,
    routes: RouteHandler = PartialFunction.empty
  ):
    def route(nextRoutes: RouteHandler) = copy(routes = routes.orElse(nextRoutes))

  class MockAPI(port: Int):
    def url: String = s"http://127.0.0.1:$port"

    def withRoutes[A](routes: Router)(body: => A): A =
      val executor = Executors.newCachedThreadPool()
      val httpServer = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0)
      val run = Try:
        httpServer.createContext("/", ex => handle(routes, ex))
        httpServer.start()
        body
      httpServer.stop(0)
      executor.shutdown()
      run.get

    private def handle(routes: Router, exchange: HttpExchange): Unit =
      val request = read(exchange)
      val response = 
        Try:
          routes.routes.orElse(routes.onNotFound)(request)
        .match
          case Success(resp) => resp
          case Failure(exn)  => routes.onError(exn, request)
      write(exchange, response)
      exchange.close()

    private def read(ex: HttpExchange): Request =
      val uri = ex.getRequestURI
      Request(
        method = Method.fromWire(ex.getRequestMethod).getOrElse(Method.GET),
        uri = Uri(
          text = uri.toString(),
          path = uri.getPath(),
          query = parseQuery(uri.getRawQuery())),
        headers = 
          ex.getRequestHeaders.asScala
            .map:
              case (param, values) => param -> values.asScala.toVector
            .toMap,
        body = ex.getRequestBody)

    private def write(ex: HttpExchange, resp: Response): Unit =
      for (header, value) <- resp.headers do
        ex.getResponseHeaders.add(header, value)
      val contentLength: Long = if resp.body.length == 0 then -1 else resp.body.length
      ex.sendResponseHeaders(resp.code, contentLength)
      if contentLength > 0 then ex.getResponseBody.write(resp.body)

    private object QueryField:
      private def splitKeyAndValue(str: String, splitLoc: Int): (String, String) =
        val key = URLDecoder.decode(str.take(splitLoc), Charset.UTF_8)
        val value = URLDecoder.decode(str.drop(splitLoc + 1), Charset.UTF_8)
        key -> value

      def unapply(str: String): Option[(String, String)] =
        val idx = str.indexOf("=")
        (str, idx) match
          case ("", _)             => None
          case (_, idx) if idx < 0 => None
          case (str, idx)          => Some(splitKeyAndValue(str, idx))

    private def parseQuery(raw: String): Map[String, String] =
      Option(raw).iterator
        .flatMap: str =>
          str.split("&").iterator
        .collect:
          case QueryField(key, value) => key -> value
        .toMap

