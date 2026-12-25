import utest.*

import jobseeker.core.*
import jobseeker.dedupe.{Deduplicator, DedupeKey, UnknownSourceTag}
import jobseeker.persistence.{DB, PostingCodec}

import java.time.Instant
import java.util.concurrent.Executors

import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration.*

/** Tests for `Deduplicator`, the pipeline's `Normalized -> Deduplicated`
  * stage, written against its Scaladoc and the batch protocol documented
  * in `docs/CACHE_SCHEMA.md` section 5.
  *
  * The settled accounting decisions under test here:
  *   - a posting whose row ended `superseded` is a `Duplicate` drop
  *     carrying the dropped posting, the winner's `posting_id`, and the
  *     `dedupe_key`;
  *   - a posting whose `stable_id` was already cached (seen before) is
  *     silently absorbed — it survives, never recorded in `duplicates`;
  *   - intra-batch duplicates resolve through the cache like any block;
  *   - carried-forward `failures` and `rejected` ride through untouched;
  *   - the window comes from `DedupeConfig.windowDays`.
  *
  * Tests run against private `:memory:` databases via `DB(CacheConfig())`
  * + `init()`, following the `BatchWriterSuite` pattern: every operation
  * is awaited, and observations run on the keep-alive connection returned
  * by `freshDb`.
  */
object DeduplicatorSuite extends TestSuite:
  val Timeout = 10.seconds
  given ExecutionContext = ExecutionContext.fromExecutor(Executors.newFixedThreadPool(4))

  def await[A](f: Future[A]): A = Await.result(f, Timeout)

  val tests = Tests:

    // --- survivors and carried-forward accounting ---

    test("a lone posting survives dedupe with empty duplicates"):
      // Per the Scaladoc: a posting with no duplicate block ends `active`
      // and is a survivor; nothing is recorded in `duplicates`.
      val (keeper, db) = freshDb()
      try
        await(db.init())
        registerSource(keeper, "adzuna", "fixture-tag")
        val stage = Deduplicator(db, DedupeConfig())
        val result = await(stage.deduplicate(normalized(posting())))
        assert(result.postings.length == 1)
        assert(result.postings.head.title == "Developer")
        assert(result.duplicates.isEmpty)
      finally
        db.close()
        keeper.close()

    test("carried-forward failures and rejected ride through untouched"):
      // Per the Scaladoc and the accounting principle: the extraction
      // failures and normalization rejections in the `Normalized` are not
      // the stage's to judge — they pass through as-is.
      val (keeper, db) = freshDb()
      try
        await(db.init())
        registerSource(keeper, "adzuna", "fixture-tag")
        val failure = ExtractFailure(Vector.fill(32)(9.toByte), "fixture failure")
        val rejection = Rejected(posting(stableId = Vector.fill(32)(8.toByte)), "fixture reason")
        val stage = Deduplicator(db, DedupeConfig())
        val result = await(
          stage.deduplicate(
            Normalized(Vector(posting()), Vector(failure), Vector(rejection))))
        assert(result.failures == Vector(failure))
        assert(result.rejected == Vector(rejection))
      finally
        db.close()
        keeper.close()

    test("an empty batch yields empty postings and duplicates"):
      // The stage's shape holds for an empty input: nothing survives,
      // nothing is dropped; carried-forward accounting still rides.
      val (keeper, db) = freshDb()
      try
        await(db.init())
        val stage = Deduplicator(db, DedupeConfig())
        val result = await(stage.deduplicate(Normalized(Vector.empty, Vector.empty, Vector.empty)))
        assert(result.postings.isEmpty)
        assert(result.duplicates.isEmpty)
      finally
        db.close()
        keeper.close()

    // --- duplicate drops ---

    test("two same-key postings drop one as a duplicate with the winner and key"):
      // Per the settled decision: the resolve pass leaves the winner
      // active and the loser superseded; the stage records the drop as a
      // `Duplicate` carrying the dropped posting, the winner's
      // `posting_id`, and the block's key. Fullest wins: the row with
      // more detail is the winner.
      val (keeper, db) = freshDb()
      try
        await(db.init())
        registerSource(keeper, "adzuna", "fixture-tag")
        val fuller = posting(
          stableId = Vector.fill(32)(1.toByte),
          description = "a much longer description of the job")
        val thinner = posting(stableId = Vector.fill(32)(2.toByte))
        val stage = Deduplicator(db, DedupeConfig())
        val result = await(stage.deduplicate(normalized(fuller, thinner)))
        assert(result.postings.length == 1)
        assert(result.duplicates.length == 1)
        val drop = result.duplicates.head
        assert(drop.posting.stableId == thinner.stableId)
        assert(drop.dedupeKey == DedupeKey(thinner))
        // The winner is the fuller row; the drop's winnerPostingId is
        // that row's posting_id in the cache.
        assert(status(keeper, 1) == "active")
        assert(status(keeper, 2) == "superseded")
        assert(drop.winnerPostingId == supersededBy(keeper, 2).get)
      finally
        db.close()
        keeper.close()

    test("the dropped posting is the one that lost, not the one listed first"):
      // The winner is chosen by fullest-wins, not by position in the
      // batch: the row carrying strictly more detail survives and the
      // plainer one is the drop — even when it was listed second. (The
      // detail_score pair decides; a tie would break to the lowest
      // posting_id, which follows insertion order.)
      val (keeper, db) = freshDb()
      try
        await(db.init())
        registerSource(keeper, "adzuna", "fixture-tag")
        // The plainer listing, listed first: no compensation, and its
        // description is well under 1000 characters, so detail_bonus
        // floors at 0 and detail_score is one short of the fuller row's.
        val plainer = posting(
          stableId = Vector.fill(32)(1.toByte),
          description = "A job.")
        // The fuller listing, listed second: a bounded compensation
        // payload adds a populated field (detail_score), and its
        // description crosses 1000 characters (detail_bonus). Strictly
        // more detail on both measures, so it wins on the score pair —
        // not on the posting_id tie-break, which would follow insertion
        // order and favor the plainer row.
        val fuller = posting(
          stableId = Vector.fill(32)(2.toByte),
          compensation = Compensation.SalaryBounded(100000, 150000),
          description = "x" * 1000)
        val stage = Deduplicator(db, DedupeConfig())
        val result = await(stage.deduplicate(normalized(plainer, fuller)))
        assert(result.postings.length == 1)
        assert(result.duplicates.length == 1)
        assert(result.postings.head.stableId == fuller.stableId)
        assert(result.duplicates.head.posting.stableId == plainer.stableId)
        assert(result.duplicates.head.dedupeKey == DedupeKey(plainer))
      finally
        db.close()
        keeper.close()

    test("cross-source duplicates with the same key drop to one survivor"):
      // Per the settled decision: intra-batch duplicates resolve through
      // the cache like any other block, whatever their sources. Two
      // postings from different sources sharing a dedupe_key produce one
      // survivor and one drop.
      val (keeper, db) = freshDb()
      try
        await(db.init())
        registerSource(keeper, "adzuna", "adzuna-tag")
        registerSource(keeper, "remotely", "remotely-tag")
        val fromAdzuna = posting(
          source = SourceTag.Adzuna("adzuna-tag"),
          stableId = Vector.fill(32)(1.toByte))
        val fromRemotely = posting(
          source = SourceTag.Remotely("remotely-tag"),
          stableId = Vector.fill(32)(2.toByte))
        val stage = Deduplicator(db, DedupeConfig())
        val result = await(stage.deduplicate(normalized(fromAdzuna, fromRemotely)))
        assert(result.postings.length == 1)
        assert(result.duplicates.length == 1)
        assert(result.duplicates.head.posting.stableId != result.postings.head.stableId)
      finally
        db.close()
        keeper.close()

    test("distinct dedupe keys do not drop each other"):
      // Different companies produce different keys: both postings are
      // survivors, and `duplicates` stays empty.
      val (keeper, db) = freshDb()
      try
        await(db.init())
        registerSource(keeper, "adzuna", "fixture-tag")
        val stage = Deduplicator(db, DedupeConfig())
        val result = await(
          stage.deduplicate(
            normalized(
              posting(company = "Acme", stableId = Vector.fill(32)(1.toByte)),
              posting(company = "Globex", stableId = Vector.fill(32)(2.toByte)))))
        assert(result.postings.length == 2)
        assert(result.duplicates.isEmpty)
      finally
        db.close()
        keeper.close()

    // --- seen before ---

    test("a re-run of the same posting is seen before, not dropped"):
      // Per the settled decision: a posting whose `stable_id` was already
      // cached hits the insert fast-path no-op. It was seen before, not
      // dropped — it survives and `duplicates` stays empty.
      val (keeper, db) = freshDb()
      try
        await(db.init())
        registerSource(keeper, "adzuna", "fixture-tag")
        val stage = Deduplicator(db, DedupeConfig())
        await(stage.deduplicate(normalized(posting())))
        val result = await(stage.deduplicate(normalized(posting())))
        assert(result.postings.length == 1)
        assert(result.duplicates.isEmpty)
        assert(count(keeper, "SELECT COUNT(*) FROM job_postings") == 1)
      finally
        db.close()
        keeper.close()

    test("a re-run of a duplicate-key pair against the cache adds no new drops"):
      // Per the settled decision, "seen before" is about the insert
      // fast-path no-op on stable_id, not about dedupe_key blocks. The
      // second run's postings were already cached, so both no-op and
      // survive; the pre-existing block state (one superseded row) is
      // reported again — the cache is the source of truth, and the
      // resolve pass re-confirms the same ordering.
      val (keeper, db) = freshDb()
      try
        await(db.init())
        registerSource(keeper, "adzuna", "fixture-tag")
        val stage = Deduplicator(db, DedupeConfig())
        val batch = normalized(
          posting(stableId = Vector.fill(32)(1.toByte)),
          posting(stableId = Vector.fill(32)(2.toByte)))
        val first = await(stage.deduplicate(batch))
        val second = await(stage.deduplicate(batch))
        // Each run reports the same accounting: one survivor, one drop.
        assert(first.postings.length == 1)
        assert(first.duplicates.length == 1)
        assert(second.postings.length == 1)
        assert(second.duplicates.length == 1)
        // And the cache holds exactly the two rows — the re-run wrote
        // nothing new.
        assert(count(keeper, "SELECT COUNT(*) FROM job_postings") == 2)
      finally
        db.close()
        keeper.close()

    // --- the window ---

    test("a dated pair outside the window stays two survivors"):
      // Per the Scaladoc and section 5: the window is a per-run parameter
      // in days; dated rows more than windowDays apart are not reposts,
      // so both survive.
      val (keeper, db) = freshDb()
      try
        await(db.init())
        registerSource(keeper, "adzuna", "fixture-tag")
        val stage = Deduplicator(db, DedupeConfig(windowDays = 3))
        val result = await(
          stage.deduplicate(
            normalized(
              posting(
                stableId = Vector.fill(32)(1.toByte),
                publishDate = Some(Instant.ofEpochSecond(1700000000))),
              posting(
                stableId = Vector.fill(32)(2.toByte),
                publishDate = Some(Instant.ofEpochSecond(1700000000 + 5 * 86400L))))))
        assert(result.postings.length == 2)
        assert(result.duplicates.isEmpty)
      finally
        db.close()
        keeper.close()

    test("a dated pair inside the window drops one as a duplicate"):
      // Both dated within the window: the pair is a repost and resolves —
      // fullest wins.
      val (keeper, db) = freshDb()
      try
        await(db.init())
        registerSource(keeper, "adzuna", "fixture-tag")
        val stage = Deduplicator(db, DedupeConfig(windowDays = 3))
        val result = await(
          stage.deduplicate(
            normalized(
              posting(
                stableId = Vector.fill(32)(1.toByte),
                publishDate = Some(Instant.ofEpochSecond(1700000000))),
              posting(
                stableId = Vector.fill(32)(2.toByte),
                publishDate = Some(Instant.ofEpochSecond(1700000000 + 2 * 86400L))))))
        assert(result.postings.length == 1)
        assert(result.duplicates.length == 1)
      finally
        db.close()
        keeper.close()

    test("the configured window decides the drop: the same pair survives under a tighter window"):
      // The window comes from the config: identical inputs, one with a
      // 3-day window drops the pair, one with a 1-day window keeps both.
      val (keeper, db) = freshDb()
      try
        await(db.init())
        registerSource(keeper, "adzuna", "fixture-tag")
        val pair = normalized(
          posting(
            stableId = Vector.fill(32)(1.toByte),
            publishDate = Some(Instant.ofEpochSecond(1700000000))),
          posting(
            stableId = Vector.fill(32)(2.toByte),
            publishDate = Some(Instant.ofEpochSecond(1700000000 + 2 * 86400L))))
        val tight = Deduplicator(db, DedupeConfig(windowDays = 1))
        val tightResult = await(tight.deduplicate(pair))
        assert(tightResult.postings.length == 2)
        assert(tightResult.duplicates.isEmpty)
        val wide = Deduplicator(db, DedupeConfig(windowDays = 3))
        val wideResult = await(wide.deduplicate(pair))
        assert(wideResult.postings.length == 1)
        assert(wideResult.duplicates.length == 1)
      finally
        db.close()
        keeper.close()

    // --- source contract ---

    test("an unregistered source tag fails with UnknownSourceTag"):
      // Per the Scaladoc: sources must be pre-registered — the batch
      // writer's contract — so an unregistered tag fails the stage with
      // the named error.
      val (keeper, db) = freshDb()
      try
        await(db.init())
        val stage = Deduplicator(db, DedupeConfig())
        val failure = await(stage.deduplicate(normalized(posting())).failed)
        assert(failure.isInstanceOf[UnknownSourceTag])
        assert(failure.asInstanceOf[UnknownSourceTag].tag == "fixture-tag")
      finally
        db.close()
        keeper.close()

  // --- isolation helper ---

  def freshDb(): (java.sql.Connection, DB) =
    val db = DB(CacheConfig()) // use private :memory: DB for tests
    await(db.usingConnection(conn => (conn, db)))

  // --- fixture helpers ---

  /** Registers a source tag, per the writer's documented requirement that
    * sources be pre-registered. Committed on the keep-alive connection so
    * the manager sees it.
    */
  def registerSource(conn: java.sql.Connection, kind: String, tag: String): Unit =
    conn
      .createStatement()
      .executeUpdate(
        s"INSERT INTO sources (kind, tag) VALUES ('${kind.replace("'", "''")}', '${tag.replace("'", "''")}')")
    conn.commit()
    ()

  def status(conn: java.sql.Connection, postingId: Long): String =
    query[String](conn, s"SELECT status FROM job_postings WHERE posting_id = $postingId").head

  def supersededBy(conn: java.sql.Connection, postingId: Long): Option[Long] =
    val stmt = conn.prepareStatement(
      s"SELECT superseded_by FROM job_postings WHERE posting_id = $postingId")
    try
      val rs = stmt.executeQuery()
      try
        if rs.next() then
          Option(rs.getObject(1)) match
            case Some(n: java.lang.Number) => Some(n.longValue())
            case other => None
        else None
      finally rs.close()
    finally stmt.close()

  def count(conn: java.sql.Connection, sqlText: String): Long =
    query[Long](conn, sqlText).head

  /** Runs a query on the keep-alive connection through raw JDBC, reading
    * each row's first column, so the caller's type argument drives the
    * conversion. SQLite boxes every INTEGER as `java.lang.Integer`, so
    * `Long` reads widen through `Number.longValue()` instead of casting.
    */
  def query[T](conn: java.sql.Connection, sqlText: String)(using ct: scala.reflect.ClassTag[T]): List[T] =
    val stmt = conn.prepareStatement(sqlText)
    try
      val rs = stmt.executeQuery()
      try
        val out = List.newBuilder[T]
        while rs.next() do
          val v = rs.getObject(1)
          out += (v match
            case _: java.lang.Long => v.asInstanceOf[T]
            case n: java.lang.Number =>
              (if (ct.runtimeClass == classOf[Long] || ct.runtimeClass == classOf[java.lang.Long])
                 n.longValue()
               else n.intValue())
                .asInstanceOf[T]
            case other => other.asInstanceOf[T])
        out.result()
      finally rs.close()
    finally stmt.close()

  // --- pipeline fixtures ---

  /** Wraps postings as the normalize stage would hand them to the dedupe
    * stage: no carried-forward accounting, so the stage's own output is
    * what the assertions see.
    */
  def normalized(postings: JobPosting*): Normalized =
    Normalized(postings.toVector, Vector.empty, Vector.empty)

  def posting(
      company: String = "Acme",
      compensation: Compensation = Compensation.Unlisted,
      description: String = "A job.",
      jobPostUrl: String = "https://acme.com/jobs/1",
      jobType: JobType = JobType.FullTime,
      location: Location = Place("Portland", Jurisdiction.State("Oregon"), Country.US),
      publishDate: Option[Instant] = Some(Instant.ofEpochSecond(1700000000)),
      source: SourceTag = SourceTag.Adzuna("fixture-tag"),
      stableId: Vector[Byte] = Vector.fill(32)(7.toByte),
      title: String = "Developer"
  ): JobPosting =
    JobPosting(
      attendance = Attendance.OnSite,
      compensation = compensation,
      description = description,
      hiringCompany = Company(company, "biotech", "https://acme.com", Country.US),
      jobType = jobType,
      location = location,
      rawText = "fixture raw text",
      source = source,
      stableId = stableId,
      title = title,
      jobPostUrl = jobPostUrl,
      publishDate = publishDate
    )