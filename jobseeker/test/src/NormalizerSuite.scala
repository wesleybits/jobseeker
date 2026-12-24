package jobseeker.normalization

import utest.*

import jobseeker.core.*

import java.time.Instant

/** Tests the documented behaviors of jobseeker.normalization.Normalizer.
  * Documented behaviors covered (docs/normalization/Normalizer.md):
  *   - normalize takes an Extracted and returns a Normalized
  *   - Publish-date filter: a populated publishDate in the future is rejected
  *     as a Rejected pair; publishDate = None passes
  *   - HTML stripping from title, hiringCompany.name, and description, with
  *     scripts and styles never leaking into the cleaned strings
  *   - rawText is never touched
  *   - Title-case normalization: book-title casing on title and company name,
  *     superfluous whitespace collapsed/trimmed, seniority tokens preserved
  *   - Accounting principle: extraction failures ride forward from the
  *     Extracted into the Normalized
  *
  * The tests run in a completely isolated environment: the normalizer is pure,
  * so no fixtures or network mocks are needed.
  */
object NormalizerSuite extends TestSuite:

  // ------------------------------------------------------------------
  // Posting factory: every field the rules don't touch is fixed here,
  // so assertions can compare postings wholesale and prove untouched
  // fields (rawText, stableId, compensation, location, ...) pass through.
  // ------------------------------------------------------------------
  def posting(
      title: String = "Scala Developer",
      companyName: String = "Acme Corp",
      description: String = "Write Scala all day.",
      publishDate: Option[Instant] = None,
      rawText: String = """{"title":"Scala Developer"}"""
  ): JobPosting =
    JobPosting(
      attendance = Attendance.Remote,
      compensation = Compensation.Unlisted,
      description = description,
      hiringCompany = Company(
        name = companyName,
        business = "software",
        website = "https://acme.example.com",
        country = Country.US),
      jobType = JobType.FullTime,
      location = Place("Austin", Jurisdiction.State("TX"), Country.US),
      rawText = rawText,
      source = SourceTag.Adzuna("unittest"),
      stableId = Vector[Byte](1, 2, 3),
      title = title,
      jobPostUrl = "https://acme.example.com/jobs/scala-dev",
      publishDate = publishDate)

  def extracted(postings: JobPosting*): Extracted =
    Extracted(postings = postings.toVector, failures = Vector.empty)

  val failure = ExtractFailure(
    stableId = Vector[Byte](9, 8, 7),
    reason = "missing title in raw payload")

  // ------------------------------------------------------------------
  // Shape: normalize takes an Extracted and returns a Normalized;
  // postings that pass every rule come out in Normalized.postings.
  // ------------------------------------------------------------------
  val tests = Tests:

    test("normalize returns a Normalized carrying clean postings"):
      val result = Normalizer.normalize(extracted(posting()))
      assert(result.isInstanceOf[Normalized])
      assert(result.postings.length == 1)
      assert(result.rejected.isEmpty)
      // a clean posting with no failures: everything rides through unchanged
      assert(result.failures.isEmpty)

    // ------------------------------------------------------------------
    // 2.1 Publish-date filter
    // ------------------------------------------------------------------
    test("a future publishDate rejects the posting with a reason"):
      // 2027-01-01T00:00:00Z is in the future as of the 2026-12-23 spec date;
      // computed against the clock so the test never goes stale
      val future = Instant.now().plusSeconds(3600)
      val result = Normalizer.normalize(extracted(
        posting(title = "Future Post", publishDate = Some(future)),
        posting(title = "Past Post", publishDate = Some(Instant.now().minusSeconds(3600)))))

      // the future-dated posting leaves the pipeline, linked to a reason
      assert(result.rejected.length == 1)
      assert(result.rejected.head.posting.title == "Future Post")
      assert(result.rejected.head.reason.nonEmpty)
      // and it does not survive in the normalized postings
      assert(!result.postings.exists(_.title == "Future Post"))
      // the past-dated posting passes the filter (and gets title-cased)
      assert(result.postings.exists(_.title == "Past Post"))

    test("a missing publishDate passes the filter"):
      // missing publication dates are not errors; the dedupe stage is
      // relied on to populate dates for postings seen before
      val result = Normalizer.normalize(extracted(posting(publishDate = None)))
      assert(result.rejected.isEmpty)
      assert(result.postings.length == 1)

    // ------------------------------------------------------------------
    // 2.2 HTML stripping — JSoup whole-text extraction
    // ------------------------------------------------------------------
    test("HTML is stripped from title, company name, and description"):
      val result = Normalizer.normalize(extracted(posting(
        title = "<h2>Scala <em>Developer</em></h2>",
        companyName = "<b>Acme <i>Corp</i></b>",
        description = "<p>Write <b>Scala</b> all&nbsp;day.</p>")))

      val cleaned = result.postings.head
      assert(!cleaned.title.contains("<"))
      assert(!cleaned.hiringCompany.name.contains("<"))
      assert(!cleaned.description.contains("<"))
      // the text content survives the scrub
      assert(cleaned.description.contains("Write Scala all"))

    test("script and style content never leaks into cleaned strings"):
      val result = Normalizer.normalize(extracted(posting(
        title = "Scala <script>var evil = 1;</script>Developer",
        companyName = "Acme <style>.secret { color: red }</style>Corp",
        description = "<style>p { margin: 0 }</style><script>document.write('x')</script><p>Real duties.</p>")))

      val cleaned = result.postings.head
      assert(!cleaned.title.contains("evil"))
      assert(!cleaned.hiringCompany.name.contains("secret"))
      assert(!cleaned.description.contains("document.write"))
      assert(!cleaned.description.contains("margin"))
      assert(cleaned.description.contains("Real duties."))

    test("rawText is never touched"):
      val raw = "<p>Literal <b>encoded</b> source data &amp; more</p>"
      val result = Normalizer.normalize(extracted(posting(
        rawText = raw,
        title = "<h1>Scala Developer</h1>",
        description = "<p>Cleaned from markup.</p>")))

      val cleaned = result.postings.head
      assert(cleaned.rawText == raw)
      // stableId hashes rawText; it must pass through untouched as well
      assert(cleaned.stableId == Vector[Byte](1, 2, 3))

    // ------------------------------------------------------------------
    // 2.3 Title-case normalization — book-title casing
    // ------------------------------------------------------------------
    test("title and company name are normalized to book-title casing"):
      val result = Normalizer.normalize(extracted(posting(
        title = "senior scala DEVELOPER",
        companyName = "acme CORP")))
      val cleaned = result.postings.head
      assert(cleaned.title == "Senior Scala Developer")
      assert(cleaned.hiringCompany.name == "Acme Corp")

    test("superfluous whitespace is collapsed and trimmed"):
      val result = Normalizer.normalize(extracted(posting(
        title = "  scala\ndeveloper   ",
        companyName = "  acme\tcorp  ",
        description = "Write   Scala   all\n\nday.")))
      val cleaned = result.postings.head
      assert(cleaned.title == "Scala Developer")
      assert(cleaned.hiringCompany.name == "Acme Corp")
      assert(!cleaned.description.contains("   "))
      assert(!cleaned.description.contains("\n"))

    test("seniority tokens are preserved as words"):
      val result = Normalizer.normalize(extracted(posting(
        title = "principal developer",
        companyName = "acme corp")))
      val cleaned = result.postings.head
      assert(cleaned.title == "Principal Developer")

    // ------------------------------------------------------------------
    // Accounting principle (docs/MVP.md section 2): extraction failures
    // ride forward into the Normalized, joining normalization rejections.
    // ------------------------------------------------------------------
    test("extraction failures ride forward into the Normalized"):
      val input = Extracted(
        postings = Vector(posting()),
        failures = Vector(failure))
      val result = Normalizer.normalize(input)
      assert(result.failures == Vector(failure))

    test("failures ride forward alongside rejections"):
      val future = Instant.now().plusSeconds(3600)
      val input = Extracted(
        postings = Vector(posting(publishDate = Some(future))),
        failures = Vector(failure))
      val result = Normalizer.normalize(input)
      assert(result.failures == Vector(failure))
      assert(result.rejected.length == 1)
      assert(result.postings.isEmpty)

    test("an empty Extracted normalizes to an empty Normalized"):
      val result = Normalizer.normalize(Extracted(Vector.empty, Vector.empty))
      assert(result.postings.isEmpty)
      assert(result.rejected.isEmpty)
      assert(result.failures.isEmpty)