package jobseeker.core.remotely

import utest.*

import schemas.given, schemas.*
import jobseeker.fixtures.mockapi.*

import upickle.default.{read, write}
import upickle.default.given


import scala.concurrent.{ExecutionContext, Future, Await}
import scala.concurrent.duration.*
import java.util.concurrent.Executors

/** Tests the documented behaviors of jobseeker.core.remotely.Client, driven
  * against the mock Remotely API. Documented behaviors covered:
  *   - jobListings returns a decoded page of listings on a 200 response
  *   - jobListings sends its pagination parameters (offset/limit) on the wire
  *   - jobListings does NOT apply the config's QueryConfig refinements; every
  *     listing on the page passes through
  *   - jobListing returns a decoded listing for a known slug
  *   - API errors are kept on the Left side rather than thrown: Remotely's
  *     standard error body (400/404/429) is decoded into an ApiError
  *   - an error body that doesn't match the standard shape is described from
  *     the HTTP status instead of throwing
  *   - a smoke test: a real job-listings API sample decodes cleanly
  */
object RemotelyClientSuite extends TestSuite:
  val Timeout = 10.seconds
  val TestResourcesDir = sys.env("MILL_TEST_RESOURCE_DIR")

  given ExecutionContext = ExecutionContext.fromExecutor(Executors.newFixedThreadPool(4))

  val empty = Router(
    onNotFound = req =>
      Response.notFound().json(
        ApiError(
          error = "Not found",
          error_code = "not_found",
          message = "not found",
          status = 404)),
    onError = (exn, req) =>
      exn.printStackTrace()
      Response.ise().json(
        ApiError(
          error = "HTTP 500",
          error_code = "unknown_endpoint",
          message = s"${exn.getClass.getSimpleName}: ${exn.getMessage}",
          status = 500)))

  // pre-cached routing patterns
  val listingsRoute = Method.GET("/api/v1/job-listings")
  val listingRoute = Method.GET("/api/v1/job-listings/{slug}")

  val mockManager = MockAPI(8082)

  // concrete givens to disambiguate write calls against the schema givens
  given listingsWriter: upickle.default.ReadWriter[JobListingsResponse] = summon[upickle.default.ReadWriter[JobListingsResponse]]
  given listingResponseWriter: upickle.default.ReadWriter[JobListingResponse] = summon[upickle.default.ReadWriter[JobListingResponse]]

  val baseConfig = Config(tag = "unittest", rootUrl = mockManager.url)

  def listing(
      slug: String = "scala-dev",
      title: String = "Scala Developer",
      description: Option[String] = None
  ): JobListing =
    JobListing(
      slug = slug,
      title = title,
      companyName = "Acme Corp",
      applicationLink = s"https://tryremotely.com/job/$slug",
      guid = Some(s"https://tryremotely.com/job/$slug"),
      description = description)

  def listingsResponse(
      jobs: Seq[JobListing],
      offset: Int = 0,
      limit: Int = 100,
      totalCount: Int = -1
  ): JobListingsResponse =
    JobListingsResponse(
      usage = "Link back to the listing URL and mention Remotely as a source.",
      updated_at = 1797627551L,
      offset = offset,
      limit = limit,
      total_count = if totalCount < 0 then jobs.size else totalCount,
      jobs = jobs.toVector)

  /** Serve the given JSON body from the list endpoint. */
  def serveListJson(body: String): Router =
    empty.route:
      case listingsRoute(_) => Response.ok().json.text(body)

  /** Serve a Remotely-standard error body from the list endpoint. */
  def serveListError(status: Response.Responder, error: ApiError): Router =
    empty.route:
      case listingsRoute(_) => status.json(error)

  /** Serve a Remotely-standard error body from the detail endpoint. */
  def serveListingError(status: Response.Responder, error: ApiError): Router =
    empty.route:
      case listingRoute(_) => status.json(error)

  val tests = Tests:

    // ------------------------------------------------------------------
    // jobListings: "Either the error sent back by Remotely, or a page of
    // job listings." A 200 body decodes into the page.
    // ------------------------------------------------------------------
    test("jobListings returns the decoded page on a successful response"):
      val expected = listingsResponse(Vector(
        listing(slug = "scala-dev"),
        listing(slug = "rust-eng", title = "Rust Engineer")))

      mockManager.withRoutes(serveListJson(write(expected))):
        val client = Client(baseConfig)
        val result = Await.result(client.jobListings(), Timeout)
        assert(result.isRight)
        assert(result.toOption.get == expected)

    test("jobListings sends the pagination parameters it was called with"):
      // documented: offset/limit are sent as query parameters; limit is
      // between 1 and 100 records per page.
      val routes =
        empty.route:
          case req @ listingsRoute(_) =>
            assert(req.uri.query.get("offset").contains("40"))
            assert(req.uri.query.get("limit").contains("10"))
            Response.ok().json.text(write(listingsResponse(Vector.empty, offset = 40, limit = 10)))

      mockManager.withRoutes(routes):
        val client = Client(baseConfig)
        val result = Await.result(client.jobListings(offset = 40, limit = 10), Timeout)
        assert(result.isRight)

    test("jobListings does not apply QueryConfig refinements"):
      // documented: "the config's QueryConfig refinements are NOT applied
      // here; every filter is applied downstream". With refinements that match
      // nothing, every listing on the page must still be returned.
      val config = baseConfig.copy(
        query = QueryConfig(
          keywords = Vector("nonexistent-keyword"),
          categories = Vector("Sales"),
          workModels = Vector(WorkModel.OnSite)))

      val expected = listingsResponse(Vector(
        listing(slug = "eng-remote", title = "Engineer"),
        listing(slug = "sales-onsite", title = "Salesperson")))

      mockManager.withRoutes(serveListJson(write(expected))):
        val client = Client(config)
        val result = Await.result(client.jobListings(), Timeout)
        assert(result.toOption.get == expected)

    // ------------------------------------------------------------------
    // jobListing: a known slug returns the listing, including the full
    // description and application link.
    // ------------------------------------------------------------------
    test("jobListing returns the decoded listing for a known slug"):
      val job = listing(
        slug = "scala-dev",
        description = Some("<h3>Description</h3><ul><li>Write Scala</li></ul>"))
      val expected = JobListingResponse(
        usage = "Link back to the listing URL and mention Remotely as a source.",
        updated_at = 1797627551L,
        job = job)

      val routes =
        empty.route:
          case req @ listingRoute(pathP) =>
            assert(pathP.get("slug").contains("scala-dev"))
            Response.ok().json.text(write(expected))

      mockManager.withRoutes(routes):
        val client = Client(baseConfig)
        val result = Await.result(client.jobListing("scala-dev"), Timeout)
        assert(result.toOption.get == expected)

    // ------------------------------------------------------------------
    // errors: kept on the Left side rather than thrown. Every endpoint
    // shares the same error shape, so the standard body is decoded into an
    // ApiError (400 invalid_parameter, 404 not_found, 429
    // rate_limit_exceeded are documented cases).
    // ------------------------------------------------------------------
    test("jobListings surfaces a Remotely error body on the Left side"):
      val error = ApiError(
        error = "Too Many Requests",
        error_code = "rate_limit_exceeded",
        message = "You have exceeded the rate limit of 100 requests per minute.",
        status = 429)

      mockManager.withRoutes(serveListError(Response.forbidden(), error)):
        val client = Client(baseConfig)
        val result = Await.result(client.jobListings(), Timeout)
        assert(result.isLeft)
        assert(result.swap.toOption.get == error)

    test("jobListing surfaces a not_found error for an unpublished listing"):
      // documented: "a listing that has expired or been unpublished returns
      // 404".
      val error = ApiError(
        error = "Not found",
        error_code = "not_found",
        message = "No published listing matches that slug.",
        status = 404)

      mockManager.withRoutes(serveListingError(Response.notFound(), error)):
        val client = Client(baseConfig)
        val result = Await.result(client.jobListing("gone-slug"), Timeout)
        assert(result.isLeft)
        assert(result.swap.toOption.get == error)

    // ------------------------------------------------------------------
    // "a body that doesn't match [the error shape] is described from the
    // HTTP status instead of being allowed to throw out of decode."
    // ------------------------------------------------------------------
    test("a non-standard error body is described from the HTTP status"):
      val body = """{"unexpected":"shape","not-an-error":true}"""

      val routes =
        empty.route:
          case listingsRoute(_) => Response.badRequest().json.text(body)

      mockManager.withRoutes(routes):
        val client = Client(baseConfig)
        val result = Await.result(client.jobListings(), Timeout)
        assert(result.isLeft)
        val error = result.swap.toOption.get
        // described from the HTTP status
        assert(error.status == 400)
        // and it carries the body, rather than throwing
        assert(error.message == body)

    test("a 200 body that can't be decoded is kept as an error, not thrown"):
      mockManager.withRoutes(serveListJson("not json at all")):
        val client = Client(baseConfig)
        val result = Await.result(client.jobListings(), Timeout)
        assert(result.isLeft)
        assert(result.swap.toOption.get.status == 200)

    // ------------------------------------------------------------------
    // ApiErrorCode parsing, documented on the schema.
    // ------------------------------------------------------------------
    test("ApiErrorCode.fromWire parses documented codes and falls back"):
      assert(ApiErrorCode.fromWire("invalid_parameter") == ApiErrorCode.InvalidParameter)
      assert(ApiErrorCode.fromWire("not_found") == ApiErrorCode.NotFound)
      assert(ApiErrorCode.fromWire("rate_limit_exceeded") == ApiErrorCode.RateLimitExceeded)
      // any code outside the documented set falls back, since the API may
      // add codes later
      assert(ApiErrorCode.fromWire("brand_new_code") == ApiErrorCode.UnknownEndpoint)
      assert(ApiErrorCode.fromWire("") == ApiErrorCode.UnknownEndpoint)

    // ------------------------------------------------------------------
    // Smoke test: serve a real job-listings API sample (collected from
    // GET /api/v1/job-listings?offset=0&limit=20) and verify the client
    // decodes it into the documented JobListingsResponse.
    // ------------------------------------------------------------------
    test("client is able to parse a real API output sample"):
      val routes =
        empty.route:
          case req @ listingsRoute(_) =>
            assert(req.uri.query.get("offset").contains("0"))
            assert(req.uri.query.get("limit").contains("20"))
            Response.ok().json.textFile(s"${TestResourcesDir}/remotely/job-listings.json")

      val slugPage = 
        mockManager.withRoutes(routes):
          val client = Client(baseConfig)
          val result = Await.result(client.jobListings(offset = 0, limit = 20), Timeout)
          assert(result.isRight)

          val page = result.toOption.get
          // the sample was collected with limit=20, so the page reports both
          assert(page.offset == 0)
          assert(page.limit == 20)
          assert(page.jobs.length == 20)
          // total_count covers all pages, and must cover this page's listings
          assert(page.total_count >= page.jobs.length)
          // attribution terms are present, as documented on the usage field
          assert(page.usage.contains("Remotely"))

          // every listing on the page carries its required fields
          assert(page.jobs.forall(_.slug.nonEmpty))
          assert(page.jobs.forall(_.title.nonEmpty))
          assert(page.jobs.forall(_.companyName.nonEmpty))
          assert(page.jobs.forall(_.applicationLink.contains("tryremotely.com")))
          page

      // the page's slugs must resolve through the detail endpoint, since
      // the slug is the path segment of the listing URL
      val firstSlug = slugPage.jobs.head.slug
      val detailRoutes =
        empty.route:
          case req @ listingRoute(pathP) =>
            assert(pathP.get("slug").contains(firstSlug))
            Response.ok().json.text(write(JobListingResponse(
              usage = slugPage.usage,
              updated_at = slugPage.updated_at,
              job = slugPage.jobs.head)))

      mockManager.withRoutes(detailRoutes):
        val detail = Await.result(Client(baseConfig).jobListing(firstSlug), Timeout)
        assert(detail.isRight)
        assert(detail.toOption.get.job.slug == firstSlug)
