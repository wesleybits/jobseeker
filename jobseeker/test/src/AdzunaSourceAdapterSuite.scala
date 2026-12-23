package jobseeker.core.adzuna

import utest.*

import jobseeker.core.*
import jobseeker.core.adzuna.schemas, schemas.*
import jobseeker.source.Adzuna
import jobseeker.fixtures.mockapi.*

import upickle.default.*

import scala.concurrent.{ExecutionContext, Await}
import scala.concurrent.duration.*
import java.util.concurrent.Executors
import java.time.Instant

/** Tests the documented behaviors of jobseeker.source.Adzuna
  * the mock Adzuna API. Documented behaviors covered:
  *   - makeRawBytes renders a Job to UTF-8 JSON bytes, and an identical Job can
  *     be stably parsed back from those bytes
  *   - makeStableId derives a SHA-256 digest from those bytes
  *   - fetch never throws: API errors become an empty JobSearchResults, and
  *     successful fetches pass through the parsed results
  *   - extract never throws, and returns the successful JobPostings alongside
  *     any extraction failures
  *   - field mapping: attendance, job type, compensation, company, location,
  *     country, source tag, raw text, and redirect URL
  */
object AdzunaSourceAdapterSuite extends TestSuite:
  val Timeout = 10.seconds
  val TestResourcesDir = sys.env("MILL_TEST_RESOURCE_DIR")

  given ExecutionContext = ExecutionContext.fromExecutor(Executors.newFixedThreadPool(4))

  val empty = Router(
    onNotFound = req =>
      Response.notFound().json(
        ApiError(exception = "HTTP 404", display = Some("not found"), doc = None)),
    onError = (_, _) => Response.ise().json(
      ApiError(exception = "HTTP 500", display = Some("mock failure"), doc = None)))

  val searchRoute = Method.GET("/jobs/{country}/search/{page}")

  val mockManager = MockAPI(8081)

  val baseConfig = Config(
    tag = "unittest",
    appId = "test",
    appKey = "test_secret",
    country = "US",
    rootUrl = mockManager.url)

  /** Serve the given JSON body from the mock search endpoint. */
  def serveJson(body: String): Router =
    empty.route:
      case searchRoute(_) => Response.ok().json.text(body)
  def makeJob(
      title: String = "Scala Developer",
      description: String = "Write Scala all day",
      contractTime: Option[ContractTime] = None,
      contractType: Option[ContractType] = None,
      salaryMin: Option[Double] = None,
      salaryMax: Option[Double] = None,
      location: Option[schemas.Location] = None,
      company: Option[schemas.Company] = None,
      redirectUrl: Option[String] = None
  ): Job =
    Job(
      id = "job-1",
      title = title,
      description = description,
      created = "2026-12-18T09:00:00Z",
      redirect_url = redirectUrl,
      contract_time = contractTime,
      contract_type = contractType,
      salary_min = salaryMin,
      salary_max = salaryMax,
      location = location,
      company = company)

  def results(jobs: Job*): JobSearchResults =
    JobSearchResults(Some(jobs.size.toDouble.round.toInt), Some(0.0), jobs.toVector)

  def searchResultsJson(results: JobSearchResults): String =
    write(results)

  /** Extract through a fresh adapter for the given config, wrapping the
    * content in a Raws tagged like the config. Returns the Extracted from
    * whatever adapter instance performed the extraction.
    */
  def extractFor(config: Config, content: JobSearchResults) =
    val raws = Raws(tag = config.tag, payload = content)
    Await.result(Adzuna(config).extract(raws), Timeout)

  val tests = Tests:

    // ------------------------------------------------------------------
    // makeRawBytes: documented as "render it to JSON, extract UTF-8 bytes",
    // and the SourceAdapter contract requires an identical post be stably
    // parseable back from those bytes.
    // ------------------------------------------------------------------
    test("makeRawBytes renders a job as UTF-8 JSON bytes that round-trip"):
      val adapter = Adzuna(baseConfig)
      val job = makeJob(
        title = "Scala Developer — Remote ✓",
        description = "Multiline\ndescription with \"quotes\"")
      val bytes = adapter.makeRawBytes(job)

      // the bytes must be valid UTF-8 text of the job's JSON encoding
      val text = new String(bytes.toArray, java.nio.charset.StandardCharsets.UTF_8)
      assert(read[Job](text) == job)

      // and the same job must produce identical bytes (stability)
      assert(adapter.makeRawBytes(job) == bytes)

    test("makeStableId is the SHA-256 digest of the raw bytes"):
      val adapter = Adzuna(baseConfig)
      val job = makeJob()
      val expected = java.security.MessageDigest
        .getInstance("SHA-256")
        .digest(adapter.makeRawBytes(job).toArray)

      assert(adapter.makeStableId(job).toVector == expected.toVector)

      // different posts hash to different stable ids
      val other = makeJob(title = "Something Else")
      assert(adapter.makeStableId(job) != adapter.makeStableId(other))

    // ------------------------------------------------------------------
    // fetch: "Given a Config, fetch job posts. Implementation must never
    // throw." The fetch result is wrapped in a Raws carrying the config
    // tag; API errors produce an empty JobSearchResults, and successful
    // fetches pass through the parsed results.
    // ------------------------------------------------------------------
    test("fetch returns parsed results on a successful search"):
      val adapter = Adzuna(baseConfig)
      val expected = results(
        makeJob(),
        makeJob(title = "Rust Engineer"))

      mockManager.withRoutes(serveJson(searchResultsJson(expected))):
        val fetched = Await.result(adapter.fetch(), Timeout)
        assert(fetched.tag == baseConfig.tag)
        assert(fetched.payload == expected)

    test("fetch never throws: an API error becomes an empty JobSearchResults"):
      val adapter = Adzuna(baseConfig)

      mockManager.withRoutes(serveJson("{}")):
        // a 200 body that can't be parsed is decoded as an ApiError by the
        // client, which fetch must swallow into an empty result
        val fetched = Await.result(adapter.fetch(), Timeout)
        assert(fetched.payload == JobSearchResults(Some(0), Some(0.0), Vector.empty))

    // ------------------------------------------------------------------
    // extract: "must never throw", returns postings alongside failures.
    // ------------------------------------------------------------------
    test("extract returns one JobPosting per result with source tagging"):
      val adapter = Adzuna(baseConfig)
      val jobs = Vector(makeJob(title = "Scala Developer"), makeJob(title = "Go Developer"))
      val content = results(jobs*)

      val extracted = extractFor(baseConfig, content)
      assert(extracted.failures.isEmpty)
      assert(extracted.postings.length == 2)
      assert(extracted.postings.map(_.title) == Vector("Scala Developer", "Go Developer"))
      assert(extracted.postings.forall(_.source == SourceTag.Adzuna(baseConfig.tag)))

    test("extract never throws on empty results"):
      val content = JobSearchResults(None, None, Vector.empty)
      val extracted = extractFor(baseConfig, content)
      assert(extracted.postings.isEmpty)
      assert(extracted.failures.isEmpty)

    // ------------------------------------------------------------------
    // JobPosting field mapping documented on buildPosting/extract helpers.
    // ------------------------------------------------------------------
    test("posting carries the raw text and redirect URL"):
      val job = makeJob(description = "The full description", redirectUrl = Some("https://example.com/ad/1"))
      val content = results(job)

      val postings = extractFor(baseConfig, content).postings
      val posting = postings.head
      assert(posting.rawText == write(job, indent = 2))
      assert(posting.description == "The full description")
      assert(posting.jobPostUrl == "https://example.com/ad/1")

    test("missing redirect URL falls back to an empty string"):
      val job = makeJob(redirectUrl = None)
      val postings = extractFor(baseConfig, results(job)).postings
      assert(postings.head.jobPostUrl == "")

    test("attendance defaults to OnSite, even for part-time contracts"):
      // documented: Adzuna doesn't expose remote/hybrid status, so OnSite is
      // the default for every contract time
      val partTime = makeJob(contractTime = Some(ContractTime.PartTime))
      val fullTime = makeJob(contractTime = Some(ContractTime.FullTime))
      val none = makeJob()

      val postings = extractFor(baseConfig, results(partTime, fullTime, none)).postings
      assert(postings.forall(_.attendance == Attendance.OnSite))

    test("contract_type Contract maps to a 1-year contract, otherwise full-time"):
      val contract = makeJob(contractType = Some(ContractType.Contract))
      val permanent = makeJob(contractType = Some(ContractType.Permanent))
      val none = makeJob()

      val postings = extractFor(baseConfig, results(contract, permanent, none)).postings
      assert(postings.head.jobType == JobType.Contract(1, ContractTermUnit.Years))
      assert(postings(1).jobType == JobType.FullTime)
      assert(postings(2).jobType == JobType.FullTime)

    test("compensation maps salary fields onto bounded, single, or unlisted"):
      val bounded = makeJob(salaryMin = Some(50000.0), salaryMax = Some(75000.0))
      val single = makeJob(salaryMin = Some(60000.0))
      val unlisted = makeJob()

      val postings = extractFor(baseConfig, results(bounded, single, unlisted)).postings
      assert(postings.head.compensation == Compensation.SalaryBounded(50000, 75000))
      assert(postings(1).compensation == Compensation.Salary(60000))
      assert(postings(2).compensation == Compensation.Unlisted)

      // a max that isn't above the min falls back to the single salary
      val inverted = makeJob(salaryMin = Some(80000.0), salaryMax = Some(70000.0))
      val invertedPostings = extractFor(baseConfig, results(inverted)).postings
      assert(invertedPostings.head.compensation == Compensation.Salary(80000))

    test("company prefers display_name, then canonical name, else Unknown"):
      val withDisplay = makeJob(company = Some(schemas.Company(Some("Acme Corp"), None)))
      val withCanonical = makeJob(company = Some(schemas.Company(None, Some("acme-corp"))))
      val displayWins = makeJob(company = Some(schemas.Company(Some("Acme Corp"), Some("acme-corp"))))
      val noCompany = makeJob()
      val emptyCompany = makeJob(company = Some(schemas.Company(None, None)))

      val postings = extractFor(
        baseConfig,
        results(withDisplay, withCanonical, displayWins, noCompany, emptyCompany)).postings
      assert(postings.head.hiringCompany.name == "Acme Corp")
      assert(postings(1).hiringCompany.name == "acme-corp")
      assert(postings(2).hiringCompany.name == "Acme Corp")
      assert(postings(3).hiringCompany.name == "Unknown")
      assert(postings(4).hiringCompany.name == "Unknown")

      // documented placeholders: business and website aren't available
      val company = postings.head.hiringCompany
      assert(company.business == "Unlisted")
      assert(company.website == "")

    test("location maps display_name, area, and jurisdiction from config country"):
      val full = makeJob(location = Some(
        schemas.Location(
          display_name = Some("Boston, MA"),
          area = Some(Vector("US", "Massachusetts", "Boston")))))
      val areaFallback = makeJob(location = Some(
        schemas.Location(display_name = None, area = Some(Vector("GB", "London")))))
      val noLocality = makeJob(location = Some(schemas.Location(None, None)))
      val noLocation = makeJob()

      val postings = extractFor(
        baseConfig,
        results(full, areaFallback, noLocality, noLocation)).postings

      assert(postings.head.location == Place(
        city = "Boston, MA",
        federalJurisdiction = Jurisdiction.State("Massachusetts"),
        country = Country.US))
      // areas are country, region, city; the jurisdiction is the second-to-last
      // area, regardless of the area list's length
      assert(postings(1).location == Place(
        city = "London",
        federalJurisdiction = Jurisdiction.State("GB"),
        country = Country.US))
      // no region in the area list means jurisdiction doesn't apply
      assert(postings(2).location == Place(
        city = "",
        federalJurisdiction = Jurisdiction.NotApplicable,
        country = Country.US))
      // documented: no location info at all falls back to Online
      assert(postings(3).location == Online(""))

    test("country comes from the config code, mapped case-insensitively"):
      def countryFor(code: String): Country =
        val config = baseConfig.copy(country = code)
        val postings = extractFor(config, results(makeJob())).postings
        postings.head.hiringCompany.country

      assert(countryFor("US") == Country.US)
      assert(countryFor("gb") == Country.UK)
      assert(countryFor("UK") == Country.UK)
      assert(countryFor("ca") == Country.CA)
      // anything unrecognized defaults to the US
      assert(countryFor("FR") == Country.US)

    test("publishDate carries Adzuna's created timestamp as an Instant"):
      // Adzuna documents created as a required ISO 8601 date-time string;
      // the adapter parses it into an Instant for the cache's
      // published_epoch column
      val job = makeJob()
      val postings = extractFor(baseConfig, results(job)).postings
      assert(postings.head.publishDate.contains(Instant.parse("2026-12-18T09:00:00Z")))

    // ------------------------------------------------------------------
    // End to end: fetch through the mock API, then extract.
    // ------------------------------------------------------------------
    test("fetch then extract produces postings against the mock API"):
      val adapter = Adzuna(baseConfig)
      val expected = results(
        makeJob(
          contractTime = Some(ContractTime.FullTime),
          contractType = Some(ContractType.Contract),
          salaryMin = Some(90000.0),
          salaryMax = Some(110000.0),
          location = Some(schemas.Location(Some("Remote, UK"), Some(Vector("UK", "England", "London")))),
          company = Some(schemas.Company(Some("Acme Corp"), None)),
          redirectUrl = Some("https://example.com/ad/9")))

      mockManager.withRoutes(serveJson(searchResultsJson(expected))):
        val fetched = Await.result(adapter.fetch(), Timeout)
        val extracted = Await.result(Adzuna(baseConfig).extract(fetched), Timeout)

        assert(extracted.failures.isEmpty)
        assert(extracted.postings.length == 1)
        val posting = extracted.postings.head
        assert(posting.title == "Scala Developer")
        assert(posting.jobType == JobType.Contract(1, ContractTermUnit.Years))
        assert(posting.compensation == Compensation.SalaryBounded(90000, 110000))
        assert(posting.location == Place(
          city = "Remote, UK",
          federalJurisdiction = Jurisdiction.State("England"),
          country = Country.US))
        assert(posting.hiringCompany.name == "Acme Corp")
        assert(posting.stableId == adapter.makeStableId(read[Job](posting.rawText)))
