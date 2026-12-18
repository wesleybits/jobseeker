package jobseeker.source

import utest.*

import jobseeker.core.*
import jobseeker.core.remotely, remotely.schemas, schemas.given, schemas.*
import jobseeker.fixtures.mockapi.*

import upickle.default.{read, write}
import upickle.default.given

import scala.concurrent.{ExecutionContext, Await}
import scala.concurrent.duration.*
import java.util.concurrent.Executors

/** Tests the documented behaviors of jobseeker.source.Remotely, driven
  * against the mock Remotely API. Documented behaviors covered:
  *   - makeRawBytes renders a JobListing to UTF-8 JSON bytes, and an identical
  *     listing can be stably parsed back from those bytes
  *   - makeStableId derives a SHA-256 digest from those bytes
  *   - fetch returns the fetched JobListingsResponse
  *   - extract never throws, and returns the successful JobPostings alongside
  *     any extraction failures
  */
object RemotelySourceAdapterSuite extends TestSuite:
  val Timeout = 10.seconds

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

  val listingsRoute = Method.GET("/api/v1/job-listings")
  val listingRoute = Method.GET("/api/v1/job-listings/{slug}")

  val mockManager = MockAPI(8083)

  // concrete given to disambiguate write calls against the schema givens
  given listingsWriter: upickle.default.ReadWriter[JobListingsResponse] = summon[upickle.default.ReadWriter[JobListingsResponse]]

  val baseConfig = remotely.Config(tag = "unittest", rootUrl = mockManager.url)

  /** An adapter instance used to name ExtractFailure in signatures. */
  private val adapter = Remotely(baseConfig)
  private type ExtractFailure = adapter.ExtractFailure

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

  /** Extract through a fresh adapter for the given config. Returns postings
    * and failures from whatever adapter instance performed the extraction.
    */
  def extractFor(config: remotely.Config, content: JobListingsResponse) =
    Await.result(Remotely(config).extract(content), Timeout)

  val tests = Tests:

    // ------------------------------------------------------------------
    // makeRawBytes: documented as "render it to JSON, and extract UTF-8
    // bytes of it", and the SourceAdapter contract requires an identical
    // post be stably parseable back from those bytes.
    // ------------------------------------------------------------------
    test("makeRawBytes renders a listing as UTF-8 JSON bytes that round-trip"):
      val adapter = Remotely(baseConfig)
      val post = listing(
        title = "Scala Developer — Remote ✓",
        description = Some("Multiline\ndescription with \"quotes\""))
      val bytes = adapter.makeRawBytes(post)

      // the bytes must be valid UTF-8 text of the listing's JSON encoding
      val text = new String(bytes.toArray, java.nio.charset.StandardCharsets.UTF_8)
      assert(read[JobListing](text) == post)

      // and the same listing must produce identical bytes (stability)
      assert(adapter.makeRawBytes(post) == bytes)

    test("makeStableId is the SHA-256 digest of the raw bytes"):
      val adapter = Remotely(baseConfig)
      val post = listing()
      val expected = java.security.MessageDigest
        .getInstance("SHA-256")
        .digest(adapter.makeRawBytes(post).toArray)

      assert(adapter.makeStableId(post).toVector == expected.toVector)

      // different posts hash to different stable ids
      val other = listing(title = "Something Else")
      assert(adapter.makeStableId(post) != adapter.makeStableId(other))

    // ------------------------------------------------------------------
    // fetch: "Given a Config, fetch job posts. Implementation must never
    // throw." The fetch result passes through what the API returned.
    // ------------------------------------------------------------------
    test("fetch returns the fetched listings response"):
      val expected = listingsResponse(Vector(
        listing(slug = "scala-dev"),
        listing(slug = "rust-eng", title = "Rust Engineer")))

      mockManager.withRoutes(serveListJson(write(expected))):
        val fetched = Await.result(Remotely(baseConfig).fetch(), Timeout)
        assert(fetched == expected)

    // ------------------------------------------------------------------
    // extract: "must never throw", returns postings alongside failures.
    // ------------------------------------------------------------------
    test("extract never throws on empty listings"):
      val content = listingsResponse(Vector.empty)
      val (postings, failures) = extractFor(baseConfig, content)
      assert(postings.isEmpty)
      assert(failures.isEmpty)

    test("extract returns postings for every listing with source tagging"):
      val content = listingsResponse(Vector(
        listing(slug = "scala-dev", title = "Scala Developer"),
        listing(slug = "go-eng", title = "Go Developer")))

      val (postings, failures) = extractFor(baseConfig, content)
      assert(failures.isEmpty)
      assert(postings.length == 2)
      assert(postings.map(_.title) == Vector("Scala Developer", "Go Developer"))
      assert(postings.forall(_.source == SourceTag.Remotely(baseConfig.tag)))

    // ------------------------------------------------------------------
    // End to end: fetch through the mock API, then extract.
    // ------------------------------------------------------------------
    test("fetch then extract produces postings against the mock API"):
      val expected = listingsResponse(Vector(
        listing(
          slug = "scala-dev",
          title = "Scala Developer",
          description = Some("<h3>📋 Description</h3><ul><li>Write Scala all day</li></ul>"))))

      mockManager.withRoutes(serveListJson(write(expected))):
        val fetched = Await.result(Remotely(baseConfig).fetch(), Timeout)
        val (postings, failures) = extractFor(baseConfig, fetched)

        assert(failures.isEmpty)
        assert(postings.length == 1)
        val posting = postings.head
        assert(posting.title == "Scala Developer")
        assert(posting.source == SourceTag.Remotely(baseConfig.tag))
        assert(posting.hiringCompany.name == "Acme Corp")
        assert(posting.stableId == adapter.makeStableId(read[JobListing](posting.rawText)))