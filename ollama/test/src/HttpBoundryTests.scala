package ollama

import ollama.test.fixtures.http.*
import ollama.http

import java.net.URI
import java.net.http.HttpClient
import java.time

import scala.concurrent.{Await, Future, ExecutionContext}
import scala.concurrent.duration.*
import scala.util.{Failure, Success, Try}
import scala.util.control.NonFatal

import utest.*
import upickle.default.*
import ollama.http.MalformedBody
import java.net.InetSocketAddress

object HttpBoundryTests extends TestSuite:
  import http.given
  given ExecutionContext = ExecutionContext.global

  case class Error(code: Int, message: String) derives ReadWriter
  case class FromServer(result: String) derives ReadWriter
  case class ToServer(a: String) derives ReadWriter

  val Timeout = 5.minutes

  def wait[T](f: Future[T]): Try[T] = Try(Await.result(f, Timeout))
  def waitReady[T](f: Future[T]): Try[Unit] = Try(Await.ready(f, Timeout))

  def withServer[T](proc: FakeHttpServer => T): T =
    val server = FakeHttpServer(
      onError =
        case exn =>
          Response
            .internalServerError
            .json(write(Error(500, exn.getMessage())))
      ,
      onNotFound = 
        case req => 
          Response
            .notFound
            .json(write(Error(404, s"${req.method.name}: ${req.path}")))
    )
    try
      proc(server)
    finally
      server.stop()

  val tests = Tests:
    test("a 2xx JSON body decodes into FromServer"):
      withServer: server =>
        val expected = FromServer("hi")
        server.route:
          case Method.GET("/api/ok", req) =>
            Response.ok.json(write(expected))
        val resp = http.get[Error, FromServer](server.uriFor("/api/ok"))
        assert(wait(resp) == Success(expected))

    test("a 2xx body that isn't JSON fails with MalformedBody"):
      val expected = "<html>"
      withServer: server =>
        server.route:
          case Method.GET("/api/not-ok", req) =>
            Response.ok.text(expected)

        val resp = http.get[Error, FromServer](server.uriFor("/api/not-ok"))
        wait(resp) match
          case Failure(http.MalformedBody(raw, cause)) =>
            println(cause)
            assert(raw == expected)
          case _ =>
            assert(false)

    test("a 204 with no body doesn't fail to decode"):
      withServer: server =>
        server.route:
          case Method.DELETE("/api/empty", req) =>
            Response.code(204)

        val resp = http.delete[Error, Unit, Unit](server.uriFor("/api/empty"), ())
        assert(wait(resp) == Success(()))

    test("a non-2xx with a decodable error carries both raw and decoded"):
      val expectedDecoded = Error(404, "GET: /api/missing")
      val expectedEncoded = write(expectedDecoded)
      withServer: server =>
        val result = http.get[Error, FromServer](server.uriFor("/api/missing"))
        assert(wait(result) == Failure(http.ServiceError(404, expectedEncoded, expectedDecoded)))

    test("a non-2xx with non-JSON body gives ErrorWithMalformedBody"):
      val expected = "<html>"
      withServer: server =>
        server.route:
          case Method.GET("/api/bad-gateway", _) =>
            Response.code(503).text(expected)

        val resp = http.get[Error, FromServer](server.uriFor("/api/bad-gateway"))
        wait(resp) match
          case Failure(http.ErrorWithMalformedBody(code, raw, _)) =>
            assert(code == 503)
            assert(raw == expected)
          case _ =>
            assert(false)

    test("a refused connection fails with TransportError"):
      val oport: Int =
        val sock = InetSocketAddress("127.0.0.1", 0)
        sock.getPort

      val result = wait(http.get[Error, FromServer](URI.create(s"http://127.0.0.1:$oport/api/refused")))
      assert(result.isFailure)
      assert(result.failed.get.isInstanceOf[http.TransportError])

    test("a server that hangs past request timeout fails with TransportError"):
      withServer: server =>
        server.route:
          case Method.GET("/api/slow", req) =>
            Thread.sleep(3.minutes.toMillis)
            Response.ok.json(write(FromServer("molassas")))
        val result = wait(http.get[Error, FromServer](server.uriFor("/api/slow")))
        assert(result.isFailure)
        assert(result.failed.get.isInstanceOf[http.TransportError])

