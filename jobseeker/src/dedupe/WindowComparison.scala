package jobseeker.dedupe

/** Answers the pairwise date-window question of `docs/DEDUPLICATION.md`
  * section 5; details in `docs/CACHE_SCHEMA.md` sections 4–5.
  *
  * The window is deliberately not a SQL predicate. Per DEDUPLICATION.md section 5 the
  * duplicate candidate set is every pair sharing a `dedupe_key` with no date
  * filter applied in SQL at all, because per decision 4.3 the match rule has
  * a null disjunct that has no SQL form:
  *
  *   - both sides dated: match when `ABS(a - b) <= window`
  *   - either side null: match unconditionally, per DEDUPLICATION.md section 5 (CACHE_SCHEMA.md 4.3).
  *
  * Keeping the comparison here means a run can use a 2, 3, or 4-day window
  * (or anything else) without touching SQL, and the null disjunct lives in
  * exactly one place instead of being spread across a predicate.
  *
  * The unit is Unix epoch seconds, matching the `published_epoch` column
  * (CACHE_SCHEMA.md 4.1): both current adapters produce second-precision timestamps.
  *
  * This object is completely pure — no database handle, no state. The
  * resolve pass calls it per pair inside the duplicate block it is
  * resolving; the comparison itself never touches the database.
  */
object WindowComparison:

  /** Whether two rows in a duplicate block are a repost of each other.
    *
    * @param aEpoch
    *   The first row's `published_epoch`, in Unix epoch seconds, or null
    * @param bEpoch
    *   The second row's `published_epoch`, in Unix epoch seconds, or null
    * @param window
    *   The maximum allowed difference between dated sides, in days. Runs
    *   use 2, 3, or 4; the value is a parameter so comparing runs never
    *   touches SQL.
    * @return
  *   `true` when the pair is within the window (both dated and no more
  *   than `window` days apart), or when either side is undated — an
  *   undated row matches any dated row and two undated rows match each
  *   other unconditionally, per DEDUPLICATION.md section 5 (CACHE_SCHEMA.md 4.3).
    */
  def matches(aEpoch: Option[Long], bEpoch: Option[Long], window: Int): Boolean =
    (aEpoch, bEpoch) match
      // Either side null: the pair matches unconditionally, per 4.3.
      case (None, _) | (_, None) => true
      // Both dated: match when the absolute difference in seconds is
      // within `window` days. The window parameter arrives in days and
      // the epochs are in seconds, so the bound converts here — the one
      // place the day/second unit meeting happens.
      case (Some(a), Some(b)) =>
        Math.abs(a - b) <= window.toLong * 86400L