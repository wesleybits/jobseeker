package jobseeker.normalization

import jobseeker.core.{Extracted, JobPosting, Normalized, Rejected}
import org.jsoup.Jsoup
import org.jsoup.safety.Safelist

import java.time.Instant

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
  def normalize(extracted: Extracted): Normalized =
    val now = Instant.now()
    val (kept, rejected) = extracted.postings.partition:
      posting => !isFutureDated(posting.publishDate, now)

    Normalized(
      postings = kept.map(clean),
      failures = extracted.failures,
      rejected = rejected.map(p => Rejected(p, futurePublishDateReason))
    )

  /** A populated publishDate lying after `now` is a data flaw: the field
    * names a moment the post appeared, so a future date can't be true.
    */
  private def isFutureDated(publishDate: Option[Instant], now: Instant): Boolean =
    publishDate.exists(_.isAfter(now))

  private val futurePublishDateReason =
    "publishDate is in the future; the field names a moment the post appeared"

  /** Strips markup from the display fields and title-cases the title and
    * company name. `rawText` is never touched: it is the literal encoded
    * data received from the source, and modifying it would break the
    * stability/reversibility invariants documented in `docs/MVP.md`
    * section 6.
    */
  private def clean(posting: JobPosting): JobPosting =
    posting.copy(
      title = titleCase(strip(posting.title)),
      description = strip(posting.description),
      hiringCompany = posting.hiringCompany.copy(
        name = titleCase(strip(posting.hiringCompany.name))
      )
    )

  /** Removes all markup using JSoup's whole-text extraction: an empty
    * Safelist permits no tags, so the output is markup-free text and script
    * or style content never leaks into the cleaned string.
    */
  private def strip(html: String): String =
    Jsoup.clean(html, new Safelist())

  /** Book-title casing: every space-delimited word capitalized — lowercased
    * first, then the head raised, so "DEVELOPER" becomes "Developer" and
    * acronyms are not special-cased. Superfluous whitespace is collapsed and
    * trimmed. Seniority tokens are held on to, since "Senior Developer" and
    * "Principal Developer" are different jobs.
    */
  private def titleCase(text: String): String =
    text
      .split("\\s+")
      .filter(_.nonEmpty)
      .map(_.toLowerCase)
      .map(word => word.head.toUpper +: word.tail)
      .mkString(" ")
