package jobseeker.core

/** Dedupe stage configuration.
  *
  * Carries the knobs the `Normalized -> Deduplicated` stage needs, separate
  * from [[CacheConfig]], which is reserved for general database
  * configuration.
  *
  * @param windowDays
  *   The date-window size in days for the dedupe stage's duplicate
  *   comparison: two dated postings sharing a `dedupe_key` count as
  *   reposts when `ABS(a - b) <= windowDays`. Per
  *   `docs/DEDUPLICATION.md` section 5, runs use 2, 3, or 4; the default
  *   is the middle of that range. The window is applied per pair in
  *   Scala, so a run can compare windows without touching SQL.
  */
case class DedupeConfig(windowDays: Int = 3)