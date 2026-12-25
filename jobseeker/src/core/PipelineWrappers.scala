package jobseeker.core

/** Progress types for the processing pipeline. Each type marks the output at
  * the end of one pipeline stage:
  *
 * {{{
 * SourceAdapter -> Raws -> Extracted -> Normalized -> Deduplicated -> Scored
 *   -> [Fanin] -> Report
 * }}}
  *
  * The wrappers exist so each stage's output can carry what the next stage
  * needs — the postings themselves, plus any failures or metadata collected
  * along the way — without overloading `JobPosting` itself with pipeline
  * state.
  *
  * The accounting principle: everything the pipeline takes out — extraction
  * failures, normalization rejections, dedupe collisions — rides forward
  * through the stage wrappers into the fan-in, so the `Report` can give an
  * accounting of what didn't make it all the way through, where things
  * failed, and largely why.
  *
 * These are stubs for the stages that haven't been implemented yet; the
 * shapes are placeholders to be settled as each stage is implemented. The
 * normalize stage is implemented against these types (`Normalized`), per
 * `docs/normalization/Normalizer.md`. The remaining source adapters will be
 * refactored onto these types once the shapes land.
  */

/** Output of the fetch stage: one raw batch per configured source.
  *
  * Wraps whatever the source's `fetch` produced, along with the source tag
  * so the batch can be traced back to the configuration that requested it.
  */
case class Raws[FetchT](
    tag: String,
    payload: FetchT
)

/** An extraction failure. Represents a problem that occurred while extracting
  * a `JobPosting` from a raw post.
  *
  * Failures reference the failed raw item by stable ID rather than carrying
  * the raw item itself: `Raws` remains the source of truth for payloads, and
  * the raw post is recoverable from it via `SourceAdapter.makeStableId`.
  *
  * @param stableId
  *   The stable ID of the failed raw post
  * @param reason
  *   Reason why extraction failed
  * @param stackTrace
  *   An optional stack trace if something threw
  */
case class ExtractFailure(
    stableId: Vector[Byte],
    reason: String,
    stackTrace: Array[StackTraceElement] = Array.empty
)

/** Output of the extract stage: postings pulled out of a `Raws`, plus the
  * failures collected while extracting.
  *
  * Extraction never throws, so problems travel here instead of as exceptions.
  *
  * @param postings
  *   The successfully extracted job postings
  * @param failures
  *   Problems encountered during extraction, collected rather than thrown
  */
case class Extracted(
    postings: Vector[JobPosting],
    failures: Vector[ExtractFailure]
)

/** A rejection recorded by the normalize stage: the posting that was taken
  * out of the pipeline, paired with why.
  *
  * The reason is a plain string for now; enriching it into a structured
  * rejection type can come later, but the linkage — which posting, and why —
  * is the point.
  *
  * @param posting
  *   The rejected job posting
  * @param reason
  *   Why the posting was rejected
  */
case class Rejected(
    posting: JobPosting,
    reason: String
)

/** Output of the normalize stage: cleaned postings, plus the accounting of
  * what didn't make it through.
  *
  * Extraction failures ride through from the `Extracted` so the reporting
  * stage can give an accounting of everything the pipeline saw: what failed,
  * where, and largely why.
  *
  * @param postings
  *   The normalized job postings
  * @param failures
  *   Extraction failures carried forward from the extract stage
  * @param rejected
  *   Each rejected posting paired with the reason it was discarded
  */
case class Normalized(
    postings: Vector[JobPosting],
    failures: Vector[ExtractFailure],
    rejected: Vector[Rejected]
)

/** A duplicate drop recorded by the dedupe stage: the posting that was
  * taken out of the pipeline, paired with what it collided with.
  *
  * The shape is settled per the accounting principle: the linkage — which
  * posting, which winner, which block — is the point, so the reporting
  * stage can explain largely why a posting never made it through.
  *
  * @param posting
  *   The dropped job posting
  * @param winnerPostingId
  *   The winning row's `posting_id` in the cache — the row's
  *   `superseded_by` value
  * @param dedupeKey
  *   The canonical `company \u001f title` key that grouped the pair into
  *   its duplicate block
  */
case class Duplicate(
    posting: JobPosting,
    winnerPostingId: Long,
    dedupeKey: String
)

/** Output of the dedupe stage: postings that survived duplicate filtering,
  * plus the accounting of what didn't make it through.
  *
  * The extraction failures and normalization rejections ride through from
  * the `Normalized`, joined with the duplicates this stage dropped, so the
  * reporting stage can account for every posting the pipeline saw.
  *
  * @param postings
  *   The deduplicated job postings
  * @param failures
  *   Extraction failures carried forward from the extract stage
  * @param rejected
  *   Normalization rejections carried forward from the normalize stage
  * @param duplicates
  *   Postings dropped as duplicates, each paired with the winner it
  *   collided with and the key that grouped them
  */
case class Deduplicated(
    postings: Vector[JobPosting],
    failures: Vector[ExtractFailure],
    rejected: Vector[Rejected],
    duplicates: Vector[Duplicate]
)

/** Output of the scoring stage: postings carrying their scores, plus the
  * accounting of what didn't make it through.
  *
  * Every upstream accounting rides through — extraction failures,
  * normalization rejections, and dedupe collisions — so the reporting stage
  * can give a full accounting of where things failed and largely why.
  *
  * Scoring output is not yet defined; see `docs/MVP.md` sections 7 and 8.
  *
  * @param scored
  *   Each posting paired with its scorecard
  * @param failures
  *   Extraction failures carried forward from the extract stage
  * @param rejected
  *   Normalization rejections carried forward from the normalize stage
  * @param duplicates
  *   Postings dropped as duplicates by the dedupe stage
  */
case class Scored(
    scored: Vector[(JobPosting, String)],
    failures: Vector[ExtractFailure],
    rejected: Vector[Rejected],
    duplicates: Vector[Duplicate]
)

/** Final output of the pipeline: the aggregated match report.
  *
  * Reporting runs in an aggregation step over the fan-in and produces a
  * single `Report` for the whole run. Its shape is unspecified until the
  * reporting stage is implemented.
  */
case class Report()