package jobseeker.dedupe

import anorm.*
import jobseeker.persistence.{CachedPosting, DB, PostingCodec}

import java.sql
import scala.concurrent.{Future, ExecutionContext}

/** Resolves pending duplicate blocks per `docs/DEDUPLICATION.md` section 7's
  * Scala half; details in `docs/CACHE_SCHEMA.md` sections 4–5.
  *
  * Per pending duplicate block:
  *   1. Read the block's rows by `dedupe_key`, restricted to `status =
  *      'active'` or `'pending'`, ordered by `detail_score DESC,
  *      detail_bonus DESC, posting_id ASC`.
  *   2. Take the first row as the winner.
  *   3. Merge via [[Merger]], inheriting best values from the losers.
  *   4. Apply [[WindowComparison]] per pair: the winner merges with rows
  *      the window matches; rows the window rejects are not its block.
  *   5. `UPDATE` the winner with the merged values, its recomputed
  *      `detail_score`/`detail_bonus`, and `status = 'active'`.
  *   6. Set every loser to `status = 'superseded'` with `superseded_by`
  *      pointing at the winner.
  *
  * The pass leaves no row in `pending`: every row it read ends either
  * `active` (as the winner) or `superseded` (as a loser).
  *
  * This is the first DB-touching object: statements are written per-user
  * here, not behind a cache class (design principle, CACHE_SCHEMA.md section 1). It runs
  * inside `DB.usingConnection`, whose transaction scope is already the
  * batch's — one transaction per operation, commit on success, rollback on
  * throw — so no Anorm `withTransaction` is used. A throw propagates out
  * of `usingConnection` and rolls the batch back.
  *
  * The `posting_sources` attribution union is the batch writer's step
  * (section 5's SQL half), not this pass's.
  *
  * @param db
  *   The connection manager whose database holds the blocks
  */
class Resolver(db: DB)(using ExecutionContext):

  /** Resolves one pending duplicate block.
    *
    * @param dedupeKey
    *   The block's canonical `company \u001f title` key
    * @param window
    *   The date-window size in days, applied per pair via
    *   [[WindowComparison]]; runs use 2, 3, or 4
    * @return
    *   A `Future` completing when the winner is written back and the
    *   losers superseded; failures propagate as failed `Future`s and
    *   roll back the enclosing transaction
    */
  def resolveBlock(dedupeKey: String, window: Int): Future[Unit] =
    db.usingConnection: conn =>
      given sql.Connection = conn
      resolveBlockOn(conn, dedupeKey, window)

  /** Resolves one pending duplicate block on a caller-supplied connection.
    *
    * Identical behavior to [[resolveBlock]] — same read, ordering, window
    * split, merge, write-back, and supersede — but running on a connection
    * the caller already holds inside its own transaction, rather than
    * opening one of its own through `DB.usingConnection`. This is what the
    * batch writer uses: its whole batch is one transaction (section 5),
    * so the resolve step must join it instead of starting a second one.
    *
    * The caller is responsible for the connection's transaction scope;
    * an exception thrown here propagates to the caller, which rolls its
    * own transaction back.
    *
    * @param conn
    *   The connection to run the block's statements on
    * @param dedupeKey
    *   The block's canonical `company \u001f title` key
    * @param window
    *   The date-window size in days, applied per pair via
    *   [[WindowComparison]]; runs use 2, 3, or 4
    */
  def resolveBlockOn(conn: sql.Connection, dedupeKey: String, window: Int): Unit =
    given sql.Connection = conn

    // Step 1 — read the block. The SELECT list is the contract: the
    // cached parser reads positionally, so it must select rowColumns in
    // schema order, then posting_id, status, superseded_by, kind, tag.
    val block: List[CachedPosting] =
      SQL(
        s"""SELECT ${PostingCodec.rowColumns},
           |  posting_id, status, superseded_by, kind, tag
           |FROM job_postings JOIN sources
           |  ON job_postings.source_id = sources.source_id
           |WHERE dedupe_key = {key}
           |  AND status IN ('active', 'pending')
           |ORDER BY detail_score DESC, detail_bonus DESC, posting_id ASC""".stripMargin)
        .on("key" -> dedupeKey)
        .as[List[PostingCodec.CachedRow]](PostingCodec.cachedRowParser.*)
        .map(PostingCodec.readCached)

    block match
      case Nil => () // no block: nothing to resolve
      case head :: tail =>
        // Step 2 — the fullest row is the winner.
        val winner = head

        // Steps 3+4 — the window splits the block around the winner.
        // A row the window matches joins the winner's merge block; a
        // row it rejects stays its own row, active, untouched.
        val (losers, outside) =
          tail.partition(row =>
            WindowComparison.matches(winner.publishedEpoch, row.publishedEpoch, window))

        // Step 5 — merge, then write the winner back with the merged
        // values and recomputed cache fields.
        val merged = Merger.mergeCached(winner, losers)
        val row = PostingCodec.write(merged.posting)
        SQL(
          """UPDATE job_postings SET
            |  title = {title}, description = {description},
            |  job_post_url = {jobPostUrl},
            |  attendance = {attendance},
            |  job_type = {jobType},
            |  contract_term = {contractTerm},
            |  contract_units = {contractUnits},
            |  comp_kind = {compKind},
            |  comp_usd = {compUsd},
            |  comp_min_usd = {compMinUsd},
            |  comp_max_usd = {compMaxUsd},
            |  location_kind = {locationKind},
            |  location_url = {locationUrl},
            |  city = {city},
            |  jur_kind = {jurKind},
            |  jur_name = {jurName},
            |  country = {country},
            |  company_name = {companyName},
            |  company_business = {companyBusiness},
            |  company_website = {companyWebsite},
            |  company_country = {companyCountry},
            |  dedupe_key = {dedupeKey},
            |  published_epoch = {publishedEpoch},
            |  detail_score = {detailScore},
            |  detail_bonus = {detailBonus},
            |  status = 'active'
            |WHERE posting_id = {postingId}""".stripMargin)
          .on(
            "title" -> row.title,
            "description" -> row.description,
            "jobPostUrl" -> row.jobPostUrl,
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
            "detailBonus" -> row.detailBonus,
            "postingId" -> winner.postingId
          )
          .execute()

        // Step 6 — losers are superseded, linked to the winner; rows
        // outside the window stay active and untouched.
        losers.foreach: loser =>
          SQL(
            """UPDATE job_postings SET status = 'superseded',
              |  superseded_by = {winnerId}
              |WHERE posting_id = {postingId}""".stripMargin)
            .on(
              "winnerId" -> winner.postingId,
              "postingId" -> loser.postingId
            )
            .execute()
        outside.foreach: outsideRow =>
          SQL("UPDATE job_postings SET status = 'active' WHERE posting_id = {postingId}")
            .on("postingId" -> outsideRow.postingId)
            .execute()
