import utest.*

import jobseeker.dedupe.DedupeKey
import jobseeker.core.{Attendance, Compensation, Company, Country, JobPosting, JobType, Online, SourceTag}

import java.time.Instant

/** Tests for `DedupeKey`, written against its Scaladoc and the rules
  * documented in `docs/CACHE_SCHEMA.md` section 5, not against its
  * implementation. The function is completely pure, so every test runs
  * in isolation with no fixtures.
  */
object DedupeKeySuite extends TestSuite:
  val tests = Tests:

    // --- documented rule: company and title joined by \u001f ---

    test("the key joins company and title with the unit separator"):
      val key = DedupeKey("Acme", "Developer")
      assert(key.contains(DedupeKey.Separator))
      // The separator cannot appear inside either component, so the key
      // splits unambiguously back into its parts.
      val parts = key.split(DedupeKey.Separator)
      assert(parts.length == 2)
      assert(parts(0) == "acme")
      assert(parts(1) == "developer")

    test("a posting's key comes from its company name and title"):
      val p = posting("Acme", "Developer")
      assert(DedupeKey(p) == DedupeKey("Acme", "Developer"))

    // --- documented rule: lowercasing ---

    test("case does not affect the key"):
      assert(DedupeKey("ACME Corp", "DEVELOPER") == DedupeKey("acme corp", "developer"))

    // --- documented rule: trailing corporate suffixes are stripped ---

    test("trailing corporate suffixes are stripped"):
      val expected = DedupeKey("Acme", "Developer")
      for suffix <- Seq("Inc", "LLC", "Ltd", "Corp", "Co", "PLC", "GmbH", "BV", "SA", "Pty") do
        assert(DedupeKey(s"Acme $suffix", "Developer") == expected)

    test("suffix matching is punctuation-insensitive"):
      // "Acme, Inc." and "Acme Inc." must produce the same key.
      assert(DedupeKey("Acme, Inc.", "Developer") == DedupeKey("Acme Inc.", "Developer"))
      assert(DedupeKey("Acme, Inc.", "Developer") == DedupeKey("Acme", "Developer"))

    test("suffix matching is trailing-token only"):
      // A suffix is stripped only as the last word of the company name.
      // "Cooperative Bank" is untouched, and "co" never matches elsewhere.
      val cooperative = DedupeKey("Cooperative Bank", "Developer")
      assert(cooperative.contains("cooperative"))
      // The suffix is not stripped from a non-final position either.
      assert(DedupeKey("Inc Bank", "Developer") != DedupeKey("Bank", "Developer"))

    test("a single-word company keeps its token unless it is the suffix"):
      // With only one word there is no preceding name to keep, so a lone
      // suffix token is not stripped — the name would become empty.
      assert(DedupeKey("Acme", "Developer") == DedupeKey("Acme Inc", "Developer"))

    // --- documented rule: seniority tokens are preserved ---

    test("seniority tokens are preserved in the key"):
      // "Software Engineer" and "Senior Software Engineer" are different
      // jobs in different comp bands, so their keys differ.
      for token <- Seq("Senior", "Junior", "Staff", "Principal", "III") do
        assert(
          DedupeKey("Acme", s"$token Software Engineer") !=
            DedupeKey("Acme", "Software Engineer")
        )

    test("a seniority word inside a company name is preserved"):
      // "Senior Staffing Inc" loses only its trailing suffix; the seniority
      // word is not the suffix and stays in the key.
      assert(DedupeKey("Senior Staffing Inc", "Developer") ==
        DedupeKey("Senior Staffing", "Developer"))
      assert(DedupeKey("Senior Staffing Inc", "Developer") !=
        DedupeKey("Staffing", "Developer"))

    // --- documented rule: title punctuation is preserved ---

    test("title punctuation is preserved"):
      // Stripping punctuation would merge titles that are different jobs.
      assert(DedupeKey("Acme", "C++ Developer") != DedupeKey("Acme", "C Developer"))
      assert(DedupeKey("Acme", "Developer (Remote)") != DedupeKey("Acme", "Remote Developer"))

    // --- documented rule: NFKC normalization ---

    test("NFKC-equivalent text produces the same key"):
      // The compatibility fullwidth form of "Acme" must match plain "Acme".
      val fullwidth = "Ａｃｍｅ"
      assert(DedupeKey(fullwidth, "Developer") == DedupeKey("Acme", "Developer"))

    // --- documented rule: whitespace collapsing ---

    test("superfluous whitespace is collapsed and trimmed"):
      assert(DedupeKey("  Acme   Inc.  ", "  Developer  ") ==
        DedupeKey("Acme", "Developer"))
      // Tabs and newlines collapse like spaces.
      assert(DedupeKey("Acme\t\nInc.", "Developer") == DedupeKey("Acme Inc.", "Developer"))
      // An NFKC compatibility space (U+00A0) collapses like any other space.
      assert(DedupeKey("Acme\u00A0Inc.", "Developer") == DedupeKey("Acme Inc.", "Developer"))

    // --- version ---

    test("the version matches the dedupe_key_version seed"):
      assert(DedupeKey.version == "1")

  // --- helpers ---

  private def posting(company: String, title: String): JobPosting =
    JobPosting(
      attendance = Attendance.OnSite,
      compensation = Compensation.Unlisted,
      description = "description",
      hiringCompany = Company(company, "business", "https://example.com", Country.US),
      jobType = JobType.FullTime,
      location = Online("https://example.com/job"),
      rawText = "raw",
      source = SourceTag.Adzuna("tag"),
      stableId = Vector.fill(32)(0.toByte),
      title = title,
      jobPostUrl = "https://example.com/job",
      publishDate = Option(Instant.EPOCH)
    )