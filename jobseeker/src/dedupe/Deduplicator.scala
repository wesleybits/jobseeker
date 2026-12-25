package jobseeker.dedupe

import anorm.*
import jobseeker.core.{DedupeConfig, Deduplicated, Duplicate, JobPosting, Normalized}
import jobseeker.persistence.{CachedPosting, DB, PostingCodec}

import java.sql
import scala.concurrent.{ExecutionContext, Future}

/** The pipeline's `Normalized -> Deduplicated` stage.
  *
  * Writes the normalized batch into the cache through [[BatchWriter]],
  * then reads the outcome back to determine what survived: the cache is
  * the single source of truth, not an in-memory re-derivation.
  *
  * The accounting decisions, settled for this stage:
  *   - A posting this batch produced whose row ended `superseded` is a
  *     duplicate drop, recorded as a [[jobseeker.core.Duplicate]]
  *     carrying the dropped posting, the winner's `posting_id` (its
  *     `superseded_by`), and the `dedupe_key` that grouped them.
  *   - A posting whose `stable_id` was already cached (the insert
  *     fast-path no-op) was *seen before*, not dropped: it is silently
  *     absorbed, never recorded in `duplicates`. Only genuine duplicate
  *     drops ride into the accounting.
  *   - The batch's own intra-batch duplicates resolve through the cache
  *     like any other block: the resolve pass leaves the winner `active`
  *     and the loser `superseded` with `superseded_by` pointing at it,
  *     and this stage reads that back.
  *   - Extraction failures and normalization rejections carried in the
  *     `Normalized` ride through untouched into the `Deduplicated`.
  *
  * The stage is DB-touching and takes its handle as a constructor
  * parameter, per the `Resolver`/`BatchWriter` convention. The window
  * comes from the [[DedupeConfig]] supplied at construction, not from
  * each call.
  *
  * Sources must be pre-registered — the batch writer's contract — so an
  * unregistered tag fails with [[UnknownSourceTag]] and rolls back the
  * batch.
  *
  * @param db
  *   The connection manager whose database holds the cache
  * @param config
  *   The dedupe stage's configuration: the date-window size in days
  */
class Deduplicator(db: DB, config: DedupeConfig)(using ExecutionContext):
  private val writer = BatchWriter(db)

  /** Runs the stage: dedupes the normalized batch through the cache.
    *
    * Writes the batch (one transaction per batch, per
    * `docs/CACHE_SCHEMA.md` section 5), then reads the outcome of this
    * batch's postings back: a row that ended `superseded` is a duplicate
    * drop paired with its winner and the key that grouped them, a row
    * that ended `active` is a survivor, and a posting whose row the fast
    * path already held (seen before) survives as its own posting.
    *
    * The read-back matches rows to the batch by `stable_id`, so a
    * superseded row that predates the batch is not attributed to it.
    *
    * @param normalized
    *   The normalize stage's output; its carried-forward `failures` and
    *   `rejected` ride through untouched
    * @return
    *   The survivors, the duplicate drops, and the carried-forward
    *   accounting; failures propagate as failed `Future`s
    */
  def deduplicate(normalized: Normalized): Future[Deduplicated] =
    if normalized.postings.isEmpty then
      Future.successful(
        Deduplicated(Vector.empty, normalized.failures, normalized.rejected, Vector.empty))
    else
      writer.writeBatch(normalized.postings.toList, config.windowDays).flatMap: _ =>
        readBack(normalized)

  /** Reads this batch's outcome back from the cache and partitions it.
    *
    * The SELECT list is the contract: `PostingCodec`'s parsers read
    * positionally, so the query selects `PostingCodec.rowColumns` in
    * schema order, then `posting_id`, `status`, `superseded_by`, and the
    * `sources` join's `kind` and `tag`, in that order. Rows are matched
    * back to the batch by `stable_id`, so only rows the batch's own
    * postings produced are attributed to it.
    */
  private def readBack(normalized: Normalized): Future[Deduplicated] =
    db.usingConnection: conn =>
      given sql.Connection = conn
      val idLiterals =
        normalized.postings.map(p => hexLiteral(p.stableId)).distinct.mkString(", ")
      val rows: List[CachedPosting] =
        SQL(
          s"""SELECT ${PostingCodec.rowColumns},
             |  posting_id, status, superseded_by, kind, tag
             |FROM job_postings JOIN sources
             |  ON job_postings.source_id = sources.source_id
             |WHERE hex(stable_id) IN ($idLiterals)""".stripMargin)
          .as[List[PostingCodec.CachedRow]](PostingCodec.cachedRowParser.*)
          .map(PostingCodec.readCached)

      // A batch may hold two postings sharing one stable_id; UNIQUE
      // collapses them to one row, so the outcome is keyed by stable id.
      val outcomeByStableId: Map[Vector[Byte], CachedPosting] =
        rows.map(row => (row.posting.stableId, row)).toMap

      val survivors = Vector.newBuilder[JobPosting]
      val duplicates = Vector.newBuilder[Duplicate]
      normalized.postings.foreach: posting =>
        outcomeByStableId.get(posting.stableId) match
          case Some(row) if row.status == "superseded" =>
            val winnerId = row.supersededBy.getOrElse(
              throw MissingSupersededBy(row.postingId))
            duplicates += Duplicate(posting, winnerId, row.dedupeKey)
          case _ =>
            // Active — a survivor. Absent — the fast-path no-op means the
            // row pre-existed (seen before, silently absorbed); either way
            // the posting itself is the survivor this stage reports.
            survivors += posting

      Deduplicated(
        survivors.result(),
        normalized.failures,
        normalized.rejected,
        duplicates.result()
      )

  /** Renders bytes as a quoted SQL hex literal matching SQLite's `hex()`
    * output — bare uppercase hex, no `x''` wrapper — for comparison
    * against `hex(stable_id)`. Stable ids are SHA-256 digests produced
    * by `SourceAdapter.makeStableId`, never free text, so the literal
    * carries no user-controlled content.
    */
  private def hexLiteral(bytes: Vector[Byte]): String =
    "'" + bytes.map(b => f"${b.toInt}%02X").mkString + "'"

/** A `superseded` row carries no `superseded_by`. The schema does not
  * enforce the link, so this surfaces the inconsistency rather than
  * defaulting.
  *
  * @param postingId
  *   The superseded row's `posting_id`
  */
case class MissingSupersededBy(postingId: Long) extends Exception:
  override def getMessage: String =
    s"Row $postingId is superseded but carries no superseded_by."