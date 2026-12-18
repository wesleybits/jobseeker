package jobseeker.core.adzuna

import utest.*

import schemas.given, schemas.*
import jobseeker.fixtures.mockapi.*

import upickle.default.*

import scala.concurrent.{ExecutionContext, Future, Await}
import scala.concurrent.duration.*
import scala.util.{Try, Success, Failure}
import java.util.concurrent.Executors

object AdzunaClientSuite extends TestSuite:
  val Timeout = 5.seconds
  val Grace = 200.millis
  val TraceLimit = 7
  val TestResourcesDir = sys.env("MILL_TEST_RESOURCE_DIR")

  given ExecutionContext = ExecutionContext.fromExecutor(Executors.newFixedThreadPool(6))

  val empty = Router(
    onNotFound = req =>
      Response.notFound().json(
        ApiError(exception = "HTTP 404", display = Some("not found"), doc = None)) ,
    onError = (exn, req) =>
      exn.printStackTrace()
      Response.ise().json(
        ApiError(
          exception = "HTTP 500",
          display = Some(s"${exn.getClass.getSimpleName}: ${exn.getMessage}"),
          doc = Some(
            s"""${exn.getClass.getSimpleName}: ${exn.getMessage}
              |Exception thrown in handler for ${req.method} ${req.uri.path}
              |Stack trace:
              |${exn.getStackTrace.take(TraceLimit).mkString("  ", "\n  ", "")}
              |""".stripMargin))))

  val mockManager = MockAPI(8080)

  // pre-cached routing patterns
  val searchRoute = Method.GET("/jobs/{country}/search/{page}")
  val categoriesRoute = Method.GET("/jobs/{country}/categories")

  val tests = Tests:
    test("client is able to parse API output"):
      val config = Config(
        tag = "smoke",
        appId = "test",
        appKey = "test_secret",
        country = "US",
        rootUrl = mockManager.url)

      val routes = 
        empty.route:
          case req @ searchRoute(pathP) =>
            assert(pathP.get("country") == Some(config.country))
            assert(pathP.get("page").flatMap(p => Try(p.toInt).toOption).fold(false)(_ >= 1))
            assert(req.uri.query.get("app_id") == Some(config.appId))
            assert(req.uri.query.get("app_key") == Some(config.appKey))
            println("sending search data")
            Response.ok().json.textFile(s"${TestResourcesDir}/adzuna/sample-search.json")
          case req @ categoriesRoute(pathP) =>
            assert(pathP.get("country") == Some(config.country))
            assert(req.uri.query.get("app_id") == Some(config.appId))
            assert(req.uri.query.get("app_key") == Some(config.appKey))
            println("Sending category data")
            Response.ok().json.textFile(s"${TestResourcesDir}/adzuna/sample-categories.json")

      mockManager.withRoutes(routes):
        val client = Client(config)
        val search = client.search(1)
        val cats = client.categories()
        assert(Await.result(search, Timeout).isRight)
        assert(Await.result(cats, Timeout).isRight)
