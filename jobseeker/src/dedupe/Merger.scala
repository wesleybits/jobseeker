package jobseeker.dedupe

import jobseeker.core.{
  Company,
  Compensation,
  JobPosting,
  JobType,
  Jurisdiction,
  Location,
  Online,
  Place
}
import jobseeker.persistence.{CachedPosting, PostingCodec}

/** Applies the per-field merge of `docs/DEDUPLICATION.md` section 6 onto a
  * duplicate block's winner, inheriting the best values from the losers.
  *
  * The precedence rules, per DEDUPLICATION.md section 6:
  *   - **Never merged:** `stable_id` and `raw_text` describe the content of
  *     the row that produced them, so the winner keeps its own; likewise
  *     `source_id`, which identifies the producing source.
  *   - **Accumulated, never overwritten:** `posting_sources` attribution
  *     rows are unioned across merged postings (the resolve pass carries
  *     this out in the database); `first_seen` keeps the earliest value;
  *     `last_seen` keeps the latest. `published_epoch` keeps the winner's
  *     own value when both sides are dated; a null side never overwrites a
  *     dated side, and a dated value never overwrites null.
  *   - **Best-value-per-field:** `description` (longest), `title`,
  *     `job_post_url`, `attendance`, `job_type`/contract payloads,
  *     `comp_kind`/payloads, `location_kind`/payloads, `company_*`. Where
  *     two rows both define a field with different values, the longer text
  *     wins for text fields and the more specific value wins for enums
  *     (`SalaryBounded` beats `Salary`, which beats `Unlisted`).
  *
  * After inheriting, the winner's `detail_score`/`detail_bonus` are
  * recomputed through `PostingCodec` — the single source of the scoring
  * rule — so the written-back row matches the merged content.
  *
  * This object is completely pure — no database handle, no state. The
  * `posting_sources` union and the status updates belong to the resolve
  * pass, not here.
  */
object Merger:

  /** Merges the losers' best values onto the winner.
    *
    * The winner is the block's fullest row, selected by the resolve pass
    * through `detail_score DESC, detail_bonus DESC, posting_id ASC`. The
    * returned posting keeps the winner's identity fields (`stableId`,
    * `rawText`, `source`) and carries the best value per remaining field.
    *
    * @param winner
    *   The block's winning posting
    * @param losers
    *   The block's remaining postings, to inherit best values from
    * @return
    *   The winner's posting with inherited fields merged in
    */
  def merge(winner: JobPosting, losers: Seq[JobPosting]): JobPosting =
    val block = winner +: losers

    // Text fields: the longest value across the block wins. Ties keep the
    // earliest (winner-first) value, so the merge is deterministic.
    def longest(pick: JobPosting => String): String =
      block.map(pick).maxBy(_.length)

    // Compensation specificity: SalaryBounded > Salary > Unlisted. Wage is
    // an incomparable kind: it beats Unlisted but never displaces a salary,
    // and a salary never displaces it.
    def compSpecificity(c: Compensation): Int = c match
      case Compensation.Unlisted => 0
      case Compensation.Wage(_) => 1
      case Compensation.Salary(_) => 2
      case Compensation.SalaryBounded(_, _) => 3
    def compensation: Compensation =
      block.map(_.compensation).maxBy(compSpecificity)

    // Employment type: Contract carries term payload, so it is the more
    // specific variant; among contracts the longer term wins.
    def jobType: JobType =
      block.map(_.jobType).maxBy:
        case JobType.FullTime => 0
        case JobType.Contract(term, _) => 1 + term

    // Jurisdiction specificity: a named jurisdiction beats NotApplicable;
    // among named ones the longer name wins.
    def jurisdictionSpecificity(j: Jurisdiction): Int = j match
      case Jurisdiction.NotApplicable => 0
      case Jurisdiction.State(name) => 1 + name.length
      case Jurisdiction.Territory(name) => 1 + name.length
      case Jurisdiction.Province(name) => 1 + name.length
      case Jurisdiction.Country(name) => 1 + name.length

    // Location: Place beats Online (per DEDUPLICATION.md section 6, a concrete location carries
    // more detail than a bare URL). Within Place, the longer city wins and
    // a named jurisdiction beats NotApplicable.
    def location: Location =
      val places = block.map(_.location).collect {
        case p: Place => p
      }
      if places.nonEmpty then
        val city = places.map(_.city).maxBy(_.length)
        val jurisdiction = places.map(_.federalJurisdiction)
          .maxBy(jurisdictionSpecificity)
        Place(city, jurisdiction, places.head.country)
      else Online(block.map(_.location).collect {
        case o: Online => o.url
      }.maxBy(_.length))

    // Company: name, business, and website are text fields (longest wins).
    // The country follows the company name's owner, since a country cannot
    // be merged independently of which company row it came from.
    val names = block.map(_.hiringCompany.name)
    val bestName = names.maxBy(_.length)
    val nameOwner = block.find(_.hiringCompany.name == bestName)
      .getOrElse(winner)

    JobPosting(
      // Never merged: identity fields stay the winner's own.
      stableId = winner.stableId,
      rawText = winner.rawText,
      source = winner.source,
      // Best-value-per-field.
      attendance = winner.attendance,
      compensation = compensation,
      description = longest(_.description),
      hiringCompany = Company(
        name = bestName,
        business = block.map(_.hiringCompany.business).maxBy(_.length),
        website = block.map(_.hiringCompany.website).maxBy(_.length),
        country = nameOwner.hiringCompany.country
      ),
      jobType = jobType,
      location = location,
      jobPostUrl = longest(_.jobPostUrl),
      title = longest(_.title),
      // Accumulated, never overwritten: the winner keeps its own date.
      publishDate = winner.publishDate
    )

  /** Merges the losers' best values onto the cached winner.
    *
    * The cache-only fields the resolve pass writes back are recomputed
    * against the merged posting: `dedupeKey` via `DedupeKey`,
    * `publishedEpoch` from the merged `publishDate`, and
    * `detailScore`/`detailBonus` via `PostingCodec`.
    *
    * @param winner
    *   The block's winning cached posting
    * @param losers
    *   The block's remaining cached postings, to inherit best values from
    * @return
    *   The winner, carrying the merged posting and recomputed cache fields
    */
  def mergeCached(winner: CachedPosting, losers: Seq[CachedPosting]): CachedPosting =
    val merged = merge(winner.posting, losers.map(_.posting))
    val row = PostingCodec.write(merged)
    winner.copy(
      posting = merged,
      dedupeKey = row.dedupeKey,
      publishedEpoch = row.publishedEpoch,
      detailScore = row.detailScore,
      detailBonus = row.detailBonus
    )