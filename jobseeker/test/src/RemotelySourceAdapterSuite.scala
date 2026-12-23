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
import java.time.Instant

/** Tests the documented behaviors of jobseeker.source.Remotely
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

  /** An adapter instance used to hash listings for stable-ID assertions. */
  private val adapter = Remotely(baseConfig)

  def listing(
      slug: String = "scala-dev",
      title: String = "Scala Developer",
      description: Option[String] = None,
      pubDate: Option[Long] = None
  ): JobListing =
    JobListing(
      slug = slug,
      title = title,
      companyName = "Acme Corp",
      applicationLink = s"https://tryremotely.com/job/$slug",
      guid = Some(s"https://tryremotely.com/job/$slug"),
      description = description,
      pubDate = pubDate)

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

  /** Extract through a fresh adapter for the given config, wrapping the
    * content in a Raws tagged like the config. Returns the Extracted from
    * whatever adapter instance performed the extraction.
    */
  def extractFor(config: remotely.Config, content: JobListingsResponse) =
    val raws = Raws(tag = config.tag, payload = content)
    Await.result(Remotely(config).extract(raws), Timeout)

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
    // throw." The fetch result is wrapped in a Raws carrying the config
    // tag; the payload passes through what the API returned.
    // ------------------------------------------------------------------
    test("fetch returns the fetched listings response"):
      val expected = listingsResponse(Vector(
        listing(slug = "scala-dev"),
        listing(slug = "rust-eng", title = "Rust Engineer")))

      mockManager.withRoutes(serveListJson(write(expected))):
        val fetched = Await.result(Remotely(baseConfig).fetch(), Timeout)
        assert(fetched.tag == baseConfig.tag)
        assert(fetched.payload == expected)

    // ------------------------------------------------------------------
    // extract: "must never throw", returns postings alongside failures.
    // ------------------------------------------------------------------
    test("extract never throws on empty listings"):
      val content = listingsResponse(Vector.empty)
      val extracted = extractFor(baseConfig, content)
      assert(extracted.postings.isEmpty)
      assert(extracted.failures.isEmpty)

    test("extract returns postings for every listing with source tagging"):
      val withDescription = listing(
        slug = "scala-dev",
        title = "Scala Developer",
        description = Some("<p>Write Scala all day</p>"))
      val detailServed = listing(slug = "rust-eng", title = "Rust Engineer")
      val detailPlain = listing(slug = "go-eng", title = "Go Developer")

      val content = listingsResponse(Vector(withDescription, detailServed, detailPlain))

      // rust-eng's detail endpoint serves its full description; go-eng's
      // detail endpoint responds successfully but without a description,
      // which the adapter has to handle gracefully
      val router = empty.route:
        case listingRoute(params) if params("slug") == "rust-eng" =>
          Response.ok().json.text(write(JobListingResponse(
            usage = "Link back to the listing URL and mention Remotely as a source.",
            updated_at = 1797627551L,
            job = listing(
              slug = "rust-eng",
              title = "Rust Engineer",
              description = Some("<h3>🦀 Description</h3><p>Write Rust all day</p>")))))
        case listingRoute(params) if params("slug") == "go-eng" =>
          Response.ok().json.text(write(JobListingResponse(
            usage = "Link back to the listing URL and mention Remotely as a source.",
            updated_at = 1797627551L,
            job = detailPlain)))

      mockManager.withRoutes(router):
        val extracted = extractFor(baseConfig, content)
        val postings = extracted.postings
        assert(extracted.failures.isEmpty)
        assert(postings.length == 3)
        assert(postings.map(_.title) == Vector("Scala Developer", "Rust Engineer", "Go Developer"))
        assert(postings.forall(_.source == SourceTag.Remotely(baseConfig.tag)))

        // the listing that arrived with a description keeps it verbatim,
        // with no detail fetch
        assert(postings.head.description == "<p>Write Scala all day</p>")
        // the listing whose detail served a description uses the full text
        assert(postings(1).description == "<h3>🦀 Description</h3><p>Write Rust all day</p>")
        // the listing whose detail offered no description is still
        // extracted, just without one
        assert(postings(2).description == "")

    // ------------------------------------------------------------------
    // publishDate: documented on the JobPosting model as the Instant of
    // publication, None when the source provides nothing.
    // Remotely carries pubDate as Unix seconds.
    //
    // Both listings carry a description so the detail endpoint is never
    // consulted; this test covers the pubDate mapping, not the detail fetch,
    // and extract must not reach out to the network for it.
    // ------------------------------------------------------------------
    test("publishDate maps pubDate to an Instant, or None when absent"):
      // Reminder: extra calls to the Remotely API happen if a listing has no description
      // BE SURE THESE ARE DEFINED FOR OTHER TESTS!
      // 2026-12-18T09:00:00Z
      val dated = listing(
        slug = "scala-dev",
        description = Some(
          "<p>Write Scala all day! Kegerator available, unlocks after 4PM. It locks after 6; if you want beer, buy it yourself.</p>"),
        pubDate = Some(1797584400L))
      val undated = listing(
        slug = "rust-eng",
        description = Some("<p>Write Rust all day</p>"))

      val content = listingsResponse(Vector(dated, undated))
      val extracted = extractFor(baseConfig, content)
      val postings = extracted.postings
      assert(extracted.failures.isEmpty)
      assert(postings.length == 2)
      assert(postings.head.publishDate.contains(Instant.ofEpochSecond(1797584400L)))
      assert(postings(1).publishDate.isEmpty)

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
        val extracted = Await.result(Remotely(baseConfig).extract(fetched), Timeout)

        assert(extracted.failures.isEmpty)
        assert(extracted.postings.length == 1)
        val posting = extracted.postings.head
        assert(posting.title == "Scala Developer")
        assert(posting.source == SourceTag.Remotely(baseConfig.tag))
        assert(posting.hiringCompany.name == "Acme Corp")
        assert(posting.stableId == adapter.makeStableId(read[JobListing](posting.rawText)))
