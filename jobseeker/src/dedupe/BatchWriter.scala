package jobseeker.dedupe

import anorm.*
import jobseeker.core.*
import jobseeker.persistence.{DB, PostingCodec}

import java.sql
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import scala.concurrent.{Future, ExecutionContext}

/** Writes a batch of postings into the cache, driving the SQL half of the
  * batch protocol documented in `docs/DEDUPLICATION.md` section 7; details in
  * `docs/CACHE_SCHEMA.md` sections 4–5.
  *
  * Per batch, in order:
  *   1. Exact-duplicate fast path: `INSERT INTO job_postings ...
  *      ON CONFLICT(stable_id) DO NOTHING`, bound per row through prepared
  *      statements — never string concatenation. `stable_id` is `UNIQUE`,
  *      so a source re-emitting the same `rawText` is a no-op.
  *   2. `posting_sources` attribution: every source that produced a
  *      posting is upserted with
  *      `last_seen = MAX(last_seen, excluded.last_seen)`, accumulated
  *      rather than overwritten per DEDUPLICATION.md section 6.
  *   3. Flag-pending: every `active` row sharing a `dedupe_key` block
  *      with another `active` row becomes `pending` — the candidate set
  *      the resolve pass reads, not a decision.
  *   4. For each `dedupe_key` the batch touched, [[Resolver.resolveBlockOn]]
  *      runs over the block with the run's `window`, on the batch's own
  *      connection.
  *
  * Transaction scope: the whole batch runs inside one `DB.usingConnection`
  * call — the manager's commit on success and rollback on throw *are* the
  * batch's transaction, so a failed batch leaves no row in `pending` and
  * no partial writes. The resolve step calls the connection-passing
  * variant rather than `resolveBlock`, which would open a second
  * transaction through the actor.
  *
  * `:now` is the batch timestamp, bound once per pass and reused for the
  * whole batch so `first_seen` and `last_seen` stay comparable across
  * rows. It is SQLite's own `datetime('now')` format —
  * `YYYY-MM-DD HH:MM:SS`, UTC, space separator — so writer-supplied
  * timestamps sort lexicographically identically to schema defaults,
  * which `MAX(last_seen, excluded.last_seen)` and any future time-based
  * `:window` is a per-run parameter in days, applied
  * per pair in Scala by the resolve pass (DEDUPLICATION.md section 5); it is deliberately
  * not a parameter of the SQL half.
  *
  * Sources must be pre-registered: `job_postings.source_id` is a foreign
  * key into `sources` with `UNIQUE (tag)`, and a posting whose tag is not
  * registered fails with [[UnknownSourceTag]] rather than the writer
  * silently creating rows.
  *
  * @param db
  *   The connection manager whose database holds the cache
  */
class BatchWriter(db: DB)(using ExecutionContext):

  /** Writes one batch of postings and resolves the blocks it touched.
    *
    * Postings are grouped by `source` internally; the SQL half runs per
    * group so `:source_id` binds once per group, per DEDUPLICATION.md section 7. An empty
    * batch is a no-op that opens and commits an empty transaction.
    *
    * @param postings
    *   The postings to write; their sources must already exist in `sources`
    * @param window
    *   The date-window size in days for the resolve pass; runs use 2, 3,
    *   or 4
    * @return
    *   A `Future` completing when every touched block is resolved;
    *   failures propagate as failed `Future`s and roll back the whole
    *   batch
    */
  def writeBatch(postings: List[JobPosting], window: Int): Future[Unit] =
    if postings.isEmpty then Future.successful(())
    else
      db.usingConnection: conn =>
        given sql.Connection = conn

        // `:now`, bound once per pass (DEDUPLICATION.md section 7): SQLite's own
        // `datetime('now')` format — `YYYY-MM-DD HH:MM:SS`, UTC — so
        // writer values and schema defaults sort identically under
        // lexicographic comparison.
        val now: String =
          DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss").format(
            Instant.now.atZone(ZoneOffset.UTC))

        // Group by source tag, preserving list order within each group
        // and first-appearance order across groups: the SQL half's
        // `posting_sources` upsert binds `:source_id` once per group.
        val groups: List[(SourceTag, List[JobPosting])] =
          postings.foldLeft(List.empty[(SourceTag, List[JobPosting])]):
            case (acc, posting) =>
              acc.indexWhere(_._1 == posting.source) match
                case -1 => (posting.source, List(posting)) :: acc
                case i =>
                  val (tag, existing) = acc(i)
                  acc.updated(i, (tag, existing :+ posting))

        // Steps 1–3 — the SQL half, per source group.
        groups.foreach: (tag, group) =>
          val rows = group.map(PostingCodec.write)

          // Step 1 — exact-duplicate fast path. One prepared statement,
          // bound per row — never string concatenation; `ON CONFLICT
          // (stable_id) DO NOTHING` makes a re-emitted rawText a no-op.
          // `first_seen` binds `:now`.
          val insertTemplate =
            SQL(
              """INSERT INTO job_postings (
                |  stable_id, title, description, job_post_url, raw_text,
                |  attendance, job_type, contract_term, contract_units,
                |  comp_kind, comp_usd, comp_min_usd, comp_max_usd,
                |  location_kind, location_url, city, jur_kind, jur_name, country,
                |  company_name, company_business, company_website, company_country,
                |  source_id, dedupe_key, published_epoch, detail_score, detail_bonus,
                |  first_seen
                |) VALUES (
                |  {stableId}, {title}, {description}, {jobPostUrl}, {rawText},
                |  {attendance}, {jobType}, {contractTerm}, {contractUnits},
                |  {compKind}, {compUsd}, {compMinUsd}, {compMaxUsd},
                |  {locationKind}, {locationUrl}, {city}, {jurKind}, {jurName}, {country},
                |  {companyName}, {companyBusiness}, {companyWebsite}, {companyCountry},
                |  {sourceId}, {dedupeKey}, {publishedEpoch}, {detailScore}, {detailBonus},
                |  {now}
                |) ON CONFLICT(stable_id) DO NOTHING""".stripMargin)
              .on(
                "sourceId" -> sourceId(conn, tag),
                "now" -> now
              )
          rows.foreach: row =>
            insertTemplate
              .on(
                "stableId" -> row.stableId.toArray,
                "title" -> row.title,
                "description" -> row.description,
                "jobPostUrl" -> row.jobPostUrl,
                "rawText" -> row.rawText.toArray,
                "attendance" -> row.attendance,
                "jobType" -> row.jobType,
                "contractTerm" -> row.contractTerm.map(_.toInt),
                "contractUnits" -> row.contractUnits,
                "compKind" -> row.compKind,
                "compUsd" -> row.compUsd.map(_.toInt),
                "compMinUsd" -> row.compMinUsd.map(_.toInt),
                "compMaxUsd" -> row.compMaxUsd.map(_.toInt),
                "locationKind" -> row.locationKind,
                "locationUrl" -> row.locationUrl,
                "city" -> row.city,
                "jurKind" -> row.jurKind,
                "jurName" -> row.jurName,
                "country" -> row.country,
                "companyName" -> row.companyName,
                "companyBusiness" -> row.companyBusiness,
                "companyWebsite" -> row.companyWebsite,
                "companyCountry" -> row.companyCountry,
                "dedupeKey" -> row.dedupeKey,
                "publishedEpoch" -> row.publishedEpoch,
                "detailScore" -> row.detailScore,
                "detailBonus" -> row.detailBonus
              )
              .executeUpdate()

          // Step 2 — attribution. Every stable_id the group wrote is
          // looked up, so a posting that already existed keeps
          // accumulating its source; `last_seen` is the MAX of the
          // stored and incoming values, both `:now`-format strings.
          // SQLite's `hex()` renders BLOBs *without* the `x''` wrapper,
          // so the literals are bare quoted hex strings.
          val idLiterals =
            rows.map(row => hexLiteral(row.stableId)).mkString(", ")
          SQL(
            s"""INSERT INTO posting_sources (posting_id, source_id, last_seen)
               |SELECT posting_id, {sourceId}, {now} FROM job_postings
               |WHERE hex(stable_id) IN ($idLiterals)
               |ON CONFLICT(posting_id, source_id)
               |DO UPDATE SET last_seen = MAX(last_seen, excluded.last_seen)""".stripMargin)
            .on("sourceId" -> sourceId(conn, tag), "now" -> now)
            .executeUpdate()

        // Step 3 — flag-pending. Every active row whose dedupe_key block
        // holds another active row becomes pending; the resolve pass
        // below decides the winner.
        SQL(
          """UPDATE job_postings
            |SET status = 'pending'
            |WHERE status = 'active'
            |  AND posting_id IN (
            |    SELECT posting_id FROM job_postings a
            |    WHERE a.status = 'active'
            |      AND EXISTS (
            |        SELECT 1 FROM job_postings b
            |        WHERE b.dedupe_key = a.dedupe_key
            |          AND b.status = 'active'
            |          AND b.posting_id <> a.posting_id
            |      )
            |  )""".stripMargin)
          .executeUpdate()

        // Step 4 — resolve every block the batch touched, on this very
        // connection, so the whole batch is one transaction. The keys
        // come from the written rows plus any pending row's key: a row
        // the flag-pending step marked shares a block with something the
        // batch wrote or with another pending row.
        val resolver = Resolver(db)
        val writtenKeys = groups.flatMap(_._2.map(DedupeKey.apply)).distinct
        val pendingKeys =
          SQL("SELECT DISTINCT dedupe_key FROM job_postings WHERE status = 'pending'")
            .as[List[String]](SqlParser.str("dedupe_key").*)
        (writtenKeys ++ pendingKeys).distinct.foreach: key =>
          resolver.resolveBlockOn(conn, key, window)

  /** Looks up a source tag's `source_id`. Sources are pre-registered per
    * the settled decision; an unregistered tag fails here with a named
    * error rather than at the foreign key, so the failure point is the
    * batch writer's contract rather than SQLite's.
    */
  private def sourceId(conn: sql.Connection, tag: SourceTag): Long =
    given sql.Connection = conn
    val tagString = tag match
      case SourceTag.Adzuna(t) => t
      case SourceTag.Remotely(t) => t
      case SourceTag.Email(t, _) => t
      case SourceTag.RSS(t, _) => t
    SQL("SELECT source_id FROM sources WHERE tag = {tag}")
      .on("tag" -> tagString)
      .as[Option[Long]](SqlParser.long("source_id").singleOpt)
      .getOrElse(throw UnknownSourceTag(tagString))

  /** Renders bytes as a quoted SQL hex literal matching SQLite's `hex()`
    * output — bare uppercase hex, no `x''` wrapper — for comparison
    * against `hex(stable_id)`. The stable_id bytes are SHA-256 digests
    * produced by `SourceAdapter.makeStableId` — never free text — so the
    * literal carries no user-controlled content; binding per-row BLOBs
    * into an `IN` list is not expressible as one statement.
    */
  private def hexLiteral(bytes: Vector[Byte]): String =
    "'" + bytes.map(b => f"${b.toInt}%02X").mkString + "'"

/** A posting's source tag is not registered in `sources`. The writer
  * requires sources to be pre-registered; this surfaces the missing
  * registration by name instead of letting the foreign-key constraint
  * fire opaquely.
  *
  * @param tag
  *   The unregistered source tag
  */
case class UnknownSourceTag(tag: String) extends Exception:
  override def getMessage: String =
    s"Source tag '$tag' is not registered in sources; register it before writing its postings."