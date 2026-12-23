package jobseeker.normalization

import jobseeker.core.{Extracted, JobPosting, Normalized, Rejected}

/** Normalizes extracted postings: cleans up noise and kicks out the postings
  * that make no sense.
  *
  * The normalizer is a completely pure operation — no database handle, no
  * state. Caching and de-duplication belong to the dedupe stage, not here.
  *
  * The rules are specified in `docs/normalization/Normalizer.md`:
  *   - JobPosting.publishDate makes sense, meaning that it happened no sooner
  *     than the current moment. Posts that are published in the future are
  *     invalid and rejected. A missing publishDate is not a rejection; the
  *     source data is noisy, and the dedupe stage is relied on to populate
  *     dates for postings seen before.
  *   - Text content of the title, company name, and description has all HTML
  *     markup removed, using JSoup. `rawText` is never touched: it is the
  *     literal encoded data received from the source.
  *   - Title and company name are normalized to title-case — book-title
  *     casing, capitalizing every space-delimited word, with superfluous
  *     whitespace removed. Seniority tokens are held on to, since a "Senior
  *     Developer" and "Principal Developer" are different jobs.
  */
object Normalizer:
  /** Normalizes a batch of extracted postings into a `Normalized`.
    *
    * Postings that pass every rule come out cleaned in `Normalized.postings`;
    * postings rejected by the publish-date check come out as `Rejected`
    * pairs, linking each rejected posting to the reason it was taken out of
    * the pipeline.
    *
    * @param extracted
    *   The postings (and any carried extraction failures) to normalize
    * @return
    *   The normalized postings, alongside the rejected postings and their
    *   reasons
    */
  def normalize(extracted: Extracted): Normalized = ???
