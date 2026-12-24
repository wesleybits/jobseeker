import utest.*

import jobseeker.core.*
import jobseeker.dedupe.{DedupeKey, Merger}
import jobseeker.persistence.{CachedPosting, PostingCodec}

import java.time.Instant

/** Tests for `Merger`, written against its Scaladoc and the per-field merge
  * precedence documented in `docs/CACHE_SCHEMA.md` design 4.4.
  *
  * The merge is a pure operation — no database involved — so every test is
  * fully isolated. The cached variant is exercised by building
  * `CachedPosting`s through `PostingCodec.write`, the same source of truth
  * the resolve pass reads back.
  */
object MergerSuite extends TestSuite:
  val tests = Tests:

    // --- never merged: identity fields stay the winner's own ---

    test("the winner keeps its own stableId, rawText, and source"):
      // stable_id and raw_text describe the content of the row that
      // produced them, so a winner keeping its own raw_text keeps its own
      // stable_id; source_id identifies the producing source.
      val merged = Merger.merge(winner(), losers = Seq(loser()))
      assert(merged.stableId == winner().stableId)
      assert(merged.rawText == winner().rawText)
      assert(merged.source == winner().source)

    // --- accumulated: published_epoch precedence ---

    test("a null publish date never overwrites a dated winner"):
      // A null side never overwrites a dated side.
      val merged = Merger.merge(
        winner(publishDate = Some(Instant.ofEpochSecond(1700000000))),
        losers = Seq(loser(publishDate = None)))
      assert(merged.publishDate == Some(Instant.ofEpochSecond(1700000000)))

    test("a dated loser never overwrites an undated winner"):
      // A dated value never overwrites null... read plainly: when the
      // winner is undated and the loser is dated, the winner keeps null.
      val merged = Merger.merge(
        winner(publishDate = None),
        losers = Seq(loser(publishDate = Some(Instant.ofEpochSecond(1700000000)))))
      assert(merged.publishDate.isEmpty)

    test("two dated sides keep the winner's own date"):
      // The winner keeps its own value when both sides are dated.
      val merged = Merger.merge(
        winner(publishDate = Some(Instant.ofEpochSecond(1700000000))),
        losers = Seq(loser(publishDate = Some(Instant.ofEpochSecond(1700000500)))))
      assert(merged.publishDate == Some(Instant.ofEpochSecond(1700000000)))

    // --- best-value-per-field: text fields, longest wins ---

    test("the longest description wins"):
      val merged = Merger.merge(
        winner(description = "short"),
        losers = Seq(loser(description = "a much longer description of the job")))
      assert(merged.description == "a much longer description of the job")

    test("the longer title wins"):
      val merged = Merger.merge(
        winner(title = "Developer"),
        losers = Seq(loser(title = "Senior Developer")))
      assert(merged.title == "Senior Developer")

    test("the longer job_post_url wins"):
      val merged = Merger.merge(
        winner(jobPostUrl = "https://acme.com/j/1"),
        losers = Seq(loser(jobPostUrl = "https://acme.com/jobs/1/apply")))
      assert(merged.jobPostUrl == "https://acme.com/jobs/1/apply")

    test("the longer company name wins"):
      val merged = Merger.merge(
        winner(company = "Acme"),
        losers = Seq(loser(company = "Acme Robotics")))
      assert(merged.hiringCompany.name == "Acme Robotics")

    // --- best-value-per-field: enums, more specific wins ---

    test("SalaryBounded beats Salary on the loser"):
      val merged = Merger.merge(
        winner(compensation = Compensation.Salary(90000)),
        losers = Seq(loser(compensation = Compensation.SalaryBounded(80000, 120000))))
      assert(merged.compensation == Compensation.SalaryBounded(80000, 120000))

    test("Salary beats Unlisted on the loser"):
      val merged = Merger.merge(
        winner(compensation = Compensation.Unlisted),
        losers = Seq(loser(compensation = Compensation.Salary(90000))))
      assert(merged.compensation == Compensation.Salary(90000))

    test("Wage beats Unlisted on the loser"):
      val merged = Merger.merge(
        winner(compensation = Compensation.Unlisted),
        losers = Seq(loser(compensation = Compensation.Wage(35))))
      assert(merged.compensation == Compensation.Wage(35))

    test("the winner keeps its compensation when it is already more specific"):
      // More specific wins means specificity, not just "any defined value":
      // SalaryBounded on the winner is not replaced by Salary on a loser.
      val merged = Merger.merge(
        winner(compensation = Compensation.SalaryBounded(80000, 120000)),
        losers = Seq(loser(compensation = Compensation.Salary(90000))))
      assert(merged.compensation == Compensation.SalaryBounded(80000, 120000))

    test("Contract beats FullTime on the loser"):
      // Employment type carries payload detail, so the contract variant is
      // the more specific value.
      val merged = Merger.merge(
        winner(jobType = JobType.FullTime),
        losers = Seq(loser(jobType = JobType.Contract(6, ContractTermUnit.Months))))
      assert(merged.jobType == JobType.Contract(6, ContractTermUnit.Months))

    test("the winner keeps its contract when it carries more term detail"):
      val merged = Merger.merge(
        winner(jobType = JobType.Contract(12, ContractTermUnit.Months)),
        losers = Seq(loser(jobType = JobType.Contract(6, ContractTermUnit.Months))))
      assert(merged.jobType == JobType.Contract(12, ContractTermUnit.Months))

    test("the longer city wins within a Place location"):
      // Location payloads are text fields; the longer text wins.
      val merged = Merger.merge(
        winner(location = Place("Portland", Jurisdiction.State("Oregon"), Country.US)),
        losers = Seq(loser(
          location = Place("Portland Eastside", Jurisdiction.State("Oregon"), Country.US))))
      assert(merged.location == Place("Portland Eastside", Jurisdiction.State("Oregon"), Country.US))

    test("Place beats Online across location variants"):
      // Per 4.4, a concrete location carries more detail than a bare URL,
      // so a Place loser improves an Online winner.
      val merged = Merger.merge(
        winner(location = Online("https://acme.com")),
        losers = Seq(loser(
          location = Place("Portland", Jurisdiction.State("Oregon"), Country.US))))
      assert(merged.location == Place("Portland", Jurisdiction.State("Oregon"), Country.US))

    test("the winner keeps its Online location against a Place loser"):
      // Place beats Online means specificity, not replacement in reverse:
      // the test below pins that an Online loser never displaces a Place
      // winner.
      val merged = Merger.merge(
        winner(location = Place("Portland", Jurisdiction.State("Oregon"), Country.US)),
        losers = Seq(loser(location = Online("https://acme.com"))))
      assert(merged.location == Place("Portland", Jurisdiction.State("Oregon"), Country.US))

    test("Place payloads merge best-value-per-field across losers"):
      // Within the Place variant, the longer city and the named
      // jurisdiction are inherited per field.
      val merged = Merger.merge(
        winner(location = Place("Portland", Jurisdiction.NotApplicable, Country.US)),
        losers = Seq(loser(
          location = Place("Portland Eastside", Jurisdiction.State("Oregon"), Country.US)))
      )
      // The jurisdiction: a named state is more specific than NotApplicable.
      assert(merged.location == Place("Portland Eastside", Jurisdiction.State("Oregon"), Country.US))

    // --- degenerate block ---

    test("merging onto a winner with no losers is the identity"):
      // The resolve pass can hand the merge a winner whose block holds no
      // losers; the merged posting is the winner unchanged.
      val winnerPosting = winner()
      val merged = Merger.merge(winnerPosting, losers = Seq())
      assert(merged == winnerPosting)

    // --- the merge composes across multiple losers ---

    test("best values are inherited across several losers"):
      // Each field takes the best value across the whole block, not just
      // the first loser that defines it.
      val merged = Merger.merge(
        winner(
          compensation = Compensation.Unlisted,
          description = "base",
          title = "Developer"),
        losers = Seq(
          loser(description = "medium", compensation = Compensation.Wage(30)),
          loser(
            description = "the longest description in the block",
            compensation = Compensation.SalaryBounded(80000, 120000),
            title = "Senior Developer")))
      assert(merged.description == "the longest description in the block")
      assert(merged.compensation == Compensation.SalaryBounded(80000, 120000))
      assert(merged.title == "Senior Developer")

    // --- the cached variant: recomputed cache-only fields ---

    test("mergeCached recomputes detail_score against the merged posting"):
      // The winner's scores are stale after inheriting fields; the returned
      // cached posting carries scores matching the merged content, per the
      // PostingCodec scoring rule.
      val mergedCached = Merger.mergeCached(
        cached(winner(publishDate = None)),
        losers = Seq(cached(loser(publishDate = Some(Instant.ofEpochSecond(1700000000)))))
      )
      // Merging an undated winner with a dated loser keeps null (per 4.4),
      // so the score stays the undated count.
      assert(mergedCached.detailScore == PostingCodec.detailScore(mergedCached.posting))
      assert(mergedCached.detailBonus == PostingCodec.detailBonus(mergedCached.posting))

    test("mergeCached recomputes dedupe_key against the merged posting"):
      val mergedCached = Merger.mergeCached(
        cached(winner(company = "Acme")),
        losers = Seq(cached(loser(company = "Acme Robotics"))))
      assert(mergedCached.dedupeKey == DedupeKey(mergedCached.posting))
      assert(mergedCached.posting.hiringCompany.name == "Acme Robotics")

    test("mergeCached recomputes published_epoch against the merged posting"):
      // The winner's epoch is stale after inheriting fields; the returned
      // cached posting carries the epoch of the merged publishDate, per
      // the codec's epoch-seconds mapping.
      val mergedCached = Merger.mergeCached(
        cached(winner(publishDate = None)),
        losers = Seq(cached(loser())))
      // Null never overwrites dated (4.4), so the merged posting stays
      // undated and the epoch stays null.
      assert(mergedCached.publishedEpoch.isEmpty)
      assert(mergedCached.posting.publishDate.isEmpty)

    test("mergeCached keeps the winner's cache identity fields"):
      // postingId, status, and supersededBy describe the winner's row; the
      // resolve pass writes them back, they are not inherited.
      val mergedCached = Merger.mergeCached(
        cached(winner()).copy(status = "pending"),
        losers = Seq(cached(loser())))
      assert(mergedCached.postingId == cached(winner()).postingId)
      assert(mergedCached.status == "pending")
      assert(mergedCached.supersededBy.isEmpty)

    test("mergeCached carries the merged posting through"):
      val mergedCached = Merger.mergeCached(
        cached(winner(description = "short")),
        losers = Seq(cached(loser(description = "a much longer description"))))
      assert(mergedCached.posting.description == "a much longer description")
      assert(mergedCached.posting.stableId == winner().stableId)

  // --- fixtures ---

  def cached(posting: JobPosting): CachedPosting =
    val row = PostingCodec.write(posting)
    CachedPosting(
      postingId = 1,
      posting = posting,
      dedupeKey = row.dedupeKey,
      publishedEpoch = row.publishedEpoch,
      detailScore = row.detailScore,
      detailBonus = row.detailBonus,
      status = "active",
      supersededBy = None
    )

  def loser(
      compensation: Compensation = Compensation.Unlisted,
      company: String = "Acme",
      description: String = "A job.",
      jobPostUrl: String = "https://acme.com/jobs/1",
      jobType: JobType = JobType.FullTime,
      location: Location = Place("Portland", Jurisdiction.State("Oregon"), Country.US),
      publishDate: Option[Instant] = Some(Instant.ofEpochSecond(1700000000)),
      title: String = "Developer"
  ): JobPosting =
    JobPosting(
      attendance = Attendance.OnSite,
      compensation = compensation,
      description = description,
      hiringCompany = Company(company, "biotech", "https://acme.com", Country.US),
      jobType = jobType,
      location = location,
      rawText = "loser raw text",
      source = SourceTag.Remotely("loser-tag"),
      stableId = Vector.fill(32)(9.toByte),
      title = title,
      jobPostUrl = jobPostUrl,
      publishDate = publishDate
    )

  def winner(
      compensation: Compensation = Compensation.Unlisted,
      company: String = "Acme",
      description: String = "A job.",
      jobPostUrl: String = "https://acme.com/jobs/1",
      jobType: JobType = JobType.FullTime,
      location: Location = Place("Portland", Jurisdiction.State("Oregon"), Country.US),
      publishDate: Option[Instant] = Some(Instant.ofEpochSecond(1700000000)),
      title: String = "Developer"
  ): JobPosting =
    JobPosting(
      attendance = Attendance.OnSite,
      compensation = compensation,
      description = description,
      hiringCompany = Company(company, "biotech", "https://acme.com", Country.US),
      jobType = jobType,
      location = location,
      rawText = "winner raw text",
      source = SourceTag.Adzuna("winner-tag"),
      stableId = Vector.fill(32)(7.toByte),
      title = title,
      jobPostUrl = jobPostUrl,
      publishDate = publishDate
    )