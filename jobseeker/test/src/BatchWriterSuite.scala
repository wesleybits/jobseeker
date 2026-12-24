import utest.*

import jobseeker.core.*
import jobseeker.dedupe.{BatchWriter, UnknownSourceTag}
import jobseeker.persistence.{DB, PostingCodec}

import java.time.Instant
import java.util.concurrent.Executors

import scala.reflect.ClassTag
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration.*

/** Tests for `BatchWriter`, written against its Scaladoc and the batch
  * protocol documented in `docs/CACHE_SCHEMA.md` section 5.
  *
  * The batch writer drives the SQL half of the protocol and calls the
  * resolve pass, all inside one transaction. Its tests run against
  * private `:memory:` databases via `DB(CacheConfig())` + `init()`,
  * following the `ResolverSuite` pattern: every operation is awaited,
  * observations run through the keep-alive connection returned by
  * `freshDb`, and fixture writes are committed on the raw connection.
  */
object BatchWriterSuite extends TestSuite:
  val Timeout = 10.seconds
  given ExecutionContext = ExecutionContext.fromExecutor(Executors.newFixedThreadPool(4))

  def await[A](f: Future[A]): A = Await.result(f, Timeout)

  // The writer's documented contract requires sources to be pre-registered;
  // fixtures register them explicitly through the keep-alive connection.

  val tests = Tests:

    // --- the insert fast path ---

    test("a written posting lands as an active row"):
      // Per section 5 step 1: the posting is inserted through the fast
      // path; a lone posting has no duplicate block, so it stays active.
      val (keeper, db) = freshDb()
      try
        await(db.init())
        registerSource(keeper, "adzuna", "fixture-tag")
        val writer = BatchWriter(db)
        await(writer.writeBatch(List(posting()), window = 3))
        assert(status(keeper, 1) == "active")
        assert(title(keeper, 1) == "Developer")
      finally
        db.close()
        keeper.close()

    test("a lone pending row written through the batch resolves to active"):
      // Per section 6: the batch leaves no row in `pending` — every row
      // ends the pass active or superseded. A lone row is its own
      // winner.
      val (keeper, db) = freshDb()
      try
        await(db.init())
        registerSource(keeper, "adzuna", "fixture-tag")
        val writer = BatchWriter(db)
        await(writer.writeBatch(List(posting()), window = 3))
        assert(status(keeper, 1) != "pending")
        assert(status(keeper, 1) == "active")
      finally
        db.close()
        keeper.close()

    test("re-writing the same stable_id is a no-op, not an error"):
      // Per section 5 step 1: `ON CONFLICT(stable_id) DO NOTHING` makes a
      // source re-emitting the same rawText a no-op; the row count is
      // unchanged and the write succeeds.
      val (keeper, db) = freshDb()
      try
        await(db.init())
        registerSource(keeper, "adzuna", "fixture-tag")
        val writer = BatchWriter(db)
        await(writer.writeBatch(List(posting()), window = 3))
        await(writer.writeBatch(List(posting()), window = 3))
        assert(count(keeper, "SELECT COUNT(*) FROM job_postings") == 1)
      finally
        db.close()
        keeper.close()

    test("written rows carry the codec's dedupe_key and detail scores"):
      // The insert binds the codec's row values: dedupe_key comes from
      // DedupeKey and detail_score/detail_bonus from PostingCodec, per
      // section 3's stored-score design.
      val (keeper, db) = freshDb()
      try
        await(db.init())
        registerSource(keeper, "adzuna", "fixture-tag")
        val p = posting()
        val row = PostingCodec.write(p)
        val writer = BatchWriter(db)
        await(writer.writeBatch(List(p), window = 3))
        assert(dedupeKey(keeper, 1) == row.dedupeKey)
        assert(detailScore(keeper, 1) == row.detailScore)
        assert(detailBonus(keeper, 1) == row.detailBonus)
      finally
        db.close()
        keeper.close()

    test("first_seen uses SQLite's datetime format and sorts with defaults"):
      // Per the Scaladoc: `:now` is `datetime('now')`-format, so a
      // writer-written `first_seen` compares lexicographically
      // identically to a schema-default one. A default-format timestamp
      // from before this write must sort before the writer's value.
      val (keeper, db) = freshDb()
      try
        await(db.init())
        registerSource(keeper, "adzuna", "fixture-tag")
        val writer = BatchWriter(db)
        await(writer.writeBatch(List(posting()), window = 3))
        // The shape matches datetime('now'): date, space, time, no zone.
        val seen = firstSeen(keeper, 1)
        assert(seen.matches("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}"))
        // And it sorts after an older default-format timestamp, which is
        // what MAX() and time-range lookups rely on.
        val older = "2020-01-01 00:00:00"
        assert(seen > older)
        assert(List(seen, older).sorted.head == older)
      finally
        db.close()
        keeper.close()

    // --- attribution ---

    test("writing a posting attributes its source in posting_sources"):
      // Per section 5 step 2 and design 4.4: every source that produced a
      // posting is recorded in posting_sources.
      val (keeper, db) = freshDb()
      try
        await(db.init())
        registerSource(keeper, "adzuna", "fixture-tag")
        val writer = BatchWriter(db)
        await(writer.writeBatch(List(posting()), window = 3))
        val tagId = sourceId(keeper, "fixture-tag")
        assert(attribution(keeper, 1, tagId))
      finally
        db.close()
        keeper.close()

    test("attribution accumulates across sources without collapsing rows"):
      // Per design 4.4: posting_sources rows are unioned across sources;
      // the two postings stay distinct rows, each attributed to its own
      // source.
      val (keeper, db) = freshDb()
      try
        await(db.init())
        registerSource(keeper, "adzuna", "adzuna-tag")
        registerSource(keeper, "remotely", "remotely-tag")
        val writer = BatchWriter(db)
        await(
          writer.writeBatch(
            List(
              posting(source = SourceTag.Adzuna("adzuna-tag")),
              posting(source = SourceTag.Remotely("remotely-tag"), stableId = Vector.fill(32)(2.toByte))),
            window = 3))
        assert(count(keeper, "SELECT COUNT(*) FROM job_postings") == 2)
        assert(count(keeper, "SELECT COUNT(*) FROM posting_sources") == 2)
      finally
        db.close()
        keeper.close()

    test("re-writing an attributed posting does not duplicate attribution"):
      // Per section 5 step 2: the upsert's conflict target is
      // (posting_id, source_id), so a re-write updates rather than
      // inserting a second row.
      val (keeper, db) = freshDb()
      try
        await(db.init())
        registerSource(keeper, "adzuna", "fixture-tag")
        val writer = BatchWriter(db)
        await(writer.writeBatch(List(posting()), window = 3))
        await(writer.writeBatch(List(posting()), window = 3))
        assert(count(keeper, "SELECT COUNT(*) FROM posting_sources") == 1)
      finally
        db.close()
        keeper.close()

    test("last_seen keeps the later of stored and incoming"):
      // Per section 5 step 2 and the Scaladoc: `last_seen` is
      // MAX(last_seen, excluded.last_seen) in the database's own format.
      // A stored default-format timestamp older than the write must not
      // displace the writer's newer value.
      val (keeper, db) = freshDb()
      try
        await(db.init())
        registerSource(keeper, "adzuna", "fixture-tag")
        val writer = BatchWriter(db)
        await(writer.writeBatch(List(posting()), window = 3))
        // Plant an older default-format last_seen on the attribution row.
        val tagId = sourceId(keeper, "fixture-tag")
        plantLastSeen(keeper, 1, tagId, "2020-01-01 00:00:00")
        await(writer.writeBatch(List(posting()), window = 3))
        // The writer's newer value wins the MAX despite the plant.
        val seen = lastSeen(keeper, 1, tagId)
        assert(seen.matches("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}"))
        assert(seen > "2020-01-01 00:00:00")
        // And a newer plant is kept: MAX never moves backwards.
        val future = "2099-01-01 00:00:00"
        plantLastSeen(keeper, 1, tagId, future)
        await(writer.writeBatch(List(posting()), window = 3))
        assert(lastSeen(keeper, 1, tagId) == future)
      finally
        db.close()
        keeper.close()

    // --- flag-pending and resolution ---

    test("two postings sharing a dedupe_key resolve to one active and one superseded"):
      // Per section 5: the flag-pending step marks the block, and the
      // resolve pass picks the fullest winner (a carries a longer
      // description, so higher detail_bonus) and supersedes b.
      val (keeper, db) = freshDb()
      try
        await(db.init())
        registerSource(keeper, "adzuna", "fixture-tag")
        val writer = BatchWriter(db)
        await(
          writer.writeBatch(
            List(
              posting(stableId = Vector.fill(32)(1.toByte), description = "a much longer description of the job"),
              posting(stableId = Vector.fill(32)(2.toByte), description = "short")),
            window = 3))
        assert(status(keeper, 1) == "active")
        assert(status(keeper, 2) == "superseded")
        assert(supersededBy(keeper, 2) == Some(1L))
      finally
        db.close()
        keeper.close()

    test("the batch leaves no row in pending"):
      // Per section 6: the resolve pass leaves no row in `pending`; every
      // row of a touched block ends active or superseded.
      val (keeper, db) = freshDb()
      try
        await(db.init())
        registerSource(keeper, "adzuna", "fixture-tag")
        val writer = BatchWriter(db)
        await(
          writer.writeBatch(
            List(
              posting(stableId = Vector.fill(32)(1.toByte)),
              posting(stableId = Vector.fill(32)(2.toByte))),
            window = 3))
        assert(count(keeper, "SELECT COUNT(*) FROM job_postings WHERE status = 'pending'") == 0)
      finally
        db.close()
        keeper.close()

    test("a pair outside the window stays two active rows"):
      // Per sections 4.3 and 5: the window is applied per pair in Scala;
      // dated rows more than window days apart are not reposts, so both
      // stay active.
      val (keeper, db) = freshDb()
      try
        await(db.init())
        registerSource(keeper, "adzuna", "fixture-tag")
        val writer = BatchWriter(db)
        await(
          writer.writeBatch(
            List(
              posting(
                stableId = Vector.fill(32)(1.toByte),
                publishDate = Some(Instant.ofEpochSecond(1700000000))),
              posting(
                stableId = Vector.fill(32)(2.toByte),
                publishDate = Some(Instant.ofEpochSecond(1700000000 + 5 * 86400L)))),
            window = 3))
        assert(status(keeper, 1) == "active")
        assert(status(keeper, 2) == "active")
      finally
        db.close()
        keeper.close()

    test("a pair inside the window resolves through the block"):
      // Both dated within the window: the pair is a repost and resolves —
      // fullest wins, so the fuller row is active and the other is
      // superseded.
      val (keeper, db) = freshDb()
      try
        await(db.init())
        registerSource(keeper, "adzuna", "fixture-tag")
        val writer = BatchWriter(db)
        await(
          writer.writeBatch(
            List(
              posting(
                stableId = Vector.fill(32)(1.toByte),
                publishDate = Some(Instant.ofEpochSecond(1700000000)),
                description = "a long " * 200),
              posting(
                stableId = Vector.fill(32)(2.toByte),
                publishDate = Some(Instant.ofEpochSecond(1700000000 + 2 * 86400L)))),
            window = 3))
        assert(status(keeper, 1) == "active")
        assert(status(keeper, 2) == "superseded")
        assert(supersededBy(keeper, 2) == Some(1L))
      finally
        db.close()
        keeper.close()

    test("a written undated posting matches a pre-existing dated row"):
      // Per 4.3: a null side matches any dated row unconditionally, so an
      // undated posting written into a block holding a dated row resolves
      // rather than staying its own row.
      val (keeper, db) = freshDb()
      try
        await(db.init())
        registerSource(keeper, "adzuna", "fixture-tag")
        val dated = insert(
          keeper,
          posting(stableId = Vector.fill(32)(1.toByte), publishDate = Some(Instant.ofEpochSecond(1700000000))))
        val writer = BatchWriter(db)
        await(writer.writeBatch(List(posting(stableId = Vector.fill(32)(2.toByte), publishDate = None)), window = 2))
        assert(status(keeper, dated) != "pending")
        assert(status(keeper, 2) != "pending")
        assert(
          Set(status(keeper, dated), status(keeper, 2)) == Set("active", "superseded"))
      finally
        db.close()
        keeper.close()

    // --- batches ---

    test("a mixed-source batch writes and resolves every group"):
      // Postings are grouped by source internally; a batch mixing two
      // sources writes both, and the cross-source duplicate pair shares a
      // dedupe_key block and resolves.
      val (keeper, db) = freshDb()
      try
        await(db.init())
        registerSource(keeper, "adzuna", "adzuna-tag")
        registerSource(keeper, "remotely", "remotely-tag")
        val writer = BatchWriter(db)
        await(
          writer.writeBatch(
            List(
              posting(source = SourceTag.Adzuna("adzuna-tag"), stableId = Vector.fill(32)(1.toByte)),
              posting(source = SourceTag.Remotely("remotely-tag"), stableId = Vector.fill(32)(2.toByte))),
            window = 3))
        assert(count(keeper, "SELECT COUNT(*) FROM job_postings") == 2)
        assert(count(keeper, "SELECT COUNT(*) FROM job_postings WHERE status = 'pending'") == 0)
        assert(
          Set(status(keeper, 1), status(keeper, 2)) == Set("active", "superseded"))
      finally
        db.close()
        keeper.close()

    test("an empty batch is a no-op"):
      // Per the Scaladoc: an empty batch opens and commits an empty
      // transaction; nothing is written and nothing fails.
      val (keeper, db) = freshDb()
      try
        await(db.init())
        val writer = BatchWriter(db)
        await(writer.writeBatch(Nil, window = 3))
        assert(count(keeper, "SELECT COUNT(*) FROM job_postings") == 0)
      finally
        db.close()
        keeper.close()

    // --- pre-registered sources ---

    test("an unregistered source tag fails with UnknownSourceTag"):
      // Per the Scaladoc: sources must be pre-registered; a posting whose
      // tag is not registered fails with the named error.
      val (keeper, db) = freshDb()
      try
        await(db.init())
        val writer = BatchWriter(db)
        val failure =
          await(writer.writeBatch(List(posting()), window = 3).failed)
        assert(failure.isInstanceOf[UnknownSourceTag])
        assert(failure.asInstanceOf[UnknownSourceTag].tag == "fixture-tag")
      finally
        db.close()
        keeper.close()

    test("a failed batch rolls back: no rows survive"):
      // Per the Scaladoc and section 6: a failed batch rolls back its
      // whole transaction. The first group's posting is written before
      // the second group's unregistered tag fails; nothing survives.
      val (keeper, db) = freshDb()
      try
        await(db.init())
        registerSource(keeper, "adzuna", "adzuna-tag")
        val writer = BatchWriter(db)
        val failure =
          await(
            writer
              .writeBatch(
                List(
                  posting(source = SourceTag.Adzuna("adzuna-tag"), stableId = Vector.fill(32)(1.toByte)),
                  posting(source = SourceTag.Remotely("unknown-tag"), stableId = Vector.fill(32)(2.toByte))),
                window = 3)
              .failed)
        assert(failure.isInstanceOf[UnknownSourceTag])
        assert(failure.asInstanceOf[UnknownSourceTag].tag == "unknown-tag")
        assert(count(keeper, "SELECT COUNT(*) FROM job_postings") == 0)
      finally
        db.close()
        keeper.close()

  // --- isolation helper ---

  def freshDb(): (java.sql.Connection, DB) =
    val db = DB(CacheConfig()) // use private :memory: DB for tests
    await(db.usingConnection(conn => (conn, db)))

  // --- fixture helpers ---

  /** A single-column read found a value its observer did not expect. */
  case class QueryMismatch(value: Any) extends Exception:
    override def getMessage: String =
      s"Query returned ${if value == null then "null" else value.toString}"

  // Observations and fixture writes run on the keep-alive connection
  // handed back by freshDb. Await every writer operation before
  // observing; the helpers run synchronously on the same connection the
  // manager is using.

  /** Registers a source tag, per the writer's documented requirement that
    * sources be pre-registered. Committed on the keep-alive connection so
    * the manager sees it.
    */
  def registerSource(conn: java.sql.Connection, kind: String, tag: String): Long =
    conn
      .createStatement()
      .executeUpdate(
        s"INSERT INTO sources (kind, tag) VALUES ('${kind.replace("'", "''")}', '${tag.replace("'", "''")}')")
    conn.commit()
    val id = sourceId(conn, tag)
    id

  def sourceId(conn: java.sql.Connection, tag: String): Long =
    query[Long](conn, s"SELECT source_id FROM sources WHERE tag = '${tag.replace("'", "''")}'").head

  def attribution(conn: java.sql.Connection, postingId: Long, sourceId: Long): Boolean =
    query[Long](
      conn,
      s"SELECT COUNT(*) FROM posting_sources WHERE posting_id = $postingId AND source_id = $sourceId"
    ).head == 1L

  def insert(conn: java.sql.Connection, posting: JobPosting, status: String = "active"): Long =
    // SourceTag carries its tag string per variant; there is no common
    // accessor, so the fixture matches the variants it registers.
    val tag = posting.source match
      case SourceTag.Adzuna(t) => t
      case SourceTag.Remotely(t) => t
      case SourceTag.Email(t, _) => t
      case SourceTag.RSS(t, _) => t
    val tagId = sourceId(conn, tag)
    val row = PostingCodec.write(posting)
    val columns = Seq(
      "stable_id", "title", "description", "job_post_url", "raw_text",
      "attendance", "job_type", "contract_term", "contract_units",
      "comp_kind", "comp_usd", "comp_min_usd", "comp_max_usd",
      "location_kind", "location_url", "city", "jur_kind", "jur_name", "country",
      "company_name", "company_business", "company_website", "company_country",
      "source_id", "dedupe_key", "published_epoch", "detail_score", "detail_bonus",
      "status"
    )
    val stmt = conn.prepareStatement(
      s"""INSERT INTO job_postings (
         |  ${columns.mkString(", ")}
         |) VALUES (${columns.map(_ => "?").mkString(", ")})""".stripMargin)
    try
      stmt.setBytes(1, row.stableId.toArray)
      stmt.setString(2, row.title)
      stmt.setString(3, row.description)
      stmt.setString(4, row.jobPostUrl)
      stmt.setBytes(5, row.rawText.toArray)
      stmt.setString(6, row.attendance)
      stmt.setString(7, row.jobType)
      row.contractTerm.foreach(stmt.setInt(8, _))
      row.contractUnits.foreach(stmt.setString(9, _))
      stmt.setString(10, row.compKind)
      row.compUsd.foreach(stmt.setInt(11, _))
      row.compMinUsd.foreach(stmt.setInt(12, _))
      row.compMaxUsd.foreach(stmt.setInt(13, _))
      stmt.setString(14, row.locationKind)
      row.locationUrl.foreach(stmt.setString(15, _))
      row.city.foreach(stmt.setString(16, _))
      row.jurKind.foreach(stmt.setString(17, _))
      row.jurName.foreach(stmt.setString(18, _))
      row.country.foreach(stmt.setString(19, _))
      stmt.setString(20, row.companyName)
      stmt.setString(21, row.companyBusiness)
      stmt.setString(22, row.companyWebsite)
      stmt.setString(23, row.companyCountry)
      stmt.setLong(24, tagId)
      stmt.setString(25, row.dedupeKey)
      row.publishedEpoch.foreach(v => stmt.setLong(26, v))
      stmt.setInt(27, row.detailScore)
      stmt.setInt(28, row.detailBonus)
      stmt.setString(29, status)
      stmt.executeUpdate()
      conn.commit()
      query[Long](conn, "SELECT MAX(posting_id) FROM job_postings").head
    finally
      stmt.close()

  def status(conn: java.sql.Connection, postingId: Long): String =
    query[String](conn, s"SELECT status FROM job_postings WHERE posting_id = $postingId").head

  def supersededBy(conn: java.sql.Connection, postingId: Long): Option[Long] =
    // Nullable INTEGER columns arrive boxed as Integer, never as Option,
    // and NULL is the null reference itself; the read widens through
    // Number.longValue instead of casting.
    val stmt = conn.prepareStatement(
      s"SELECT superseded_by FROM job_postings WHERE posting_id = $postingId")
    try
      val rs = stmt.executeQuery()
      try
        if rs.next() then
          Option(rs.getObject(1)) match
            case Some(n: java.lang.Number) => Some(n.longValue())
            case other => throw QueryMismatch(other)
        else None
      finally rs.close()
    finally stmt.close()

  def title(conn: java.sql.Connection, postingId: Long): String =
    query[String](conn, s"SELECT title FROM job_postings WHERE posting_id = $postingId").head

  def dedupeKey(conn: java.sql.Connection, postingId: Long): String =
    query[String](conn, s"SELECT dedupe_key FROM job_postings WHERE posting_id = $postingId").head

  def detailScore(conn: java.sql.Connection, postingId: Long): Int =
    query[Int](conn, s"SELECT detail_score FROM job_postings WHERE posting_id = $postingId").head

  def detailBonus(conn: java.sql.Connection, postingId: Long): Int =
    query[Int](conn, s"SELECT detail_bonus FROM job_postings WHERE posting_id = $postingId").head

  def firstSeen(conn: java.sql.Connection, postingId: Long): String =
    query[String](conn, s"SELECT first_seen FROM job_postings WHERE posting_id = $postingId").head

  def lastSeen(conn: java.sql.Connection, postingId: Long, sourceId: Long): String =
    query[String](
      conn,
      s"SELECT last_seen FROM posting_sources WHERE posting_id = $postingId AND source_id = $sourceId"
    ).head

  /** Overwrites an attribution row's `last_seen` with a fixture value,
    * through the database's own `datetime`-compatible string column, so
    * MAX comparisons can be exercised against planted timestamps.
    * Committed so the manager sees the plant.
    */
  def plantLastSeen(
      conn: java.sql.Connection,
      postingId: Long,
      sourceId: Long,
      value: String
  ): Unit =
    conn
      .createStatement()
      .executeUpdate(
        s"""UPDATE posting_sources SET last_seen = '${value.replace("'", "''")}'
           |WHERE posting_id = $postingId AND source_id = $sourceId""".stripMargin)
    conn.commit()

  def count(conn: java.sql.Connection, sqlText: String): Long =
    query[Long](conn, sqlText).head

  /** Runs a query on the keep-alive connection through raw JDBC, reading
    * each row's first column through `getColumn`, so the caller's type
    * argument drives the conversion. Anorm 3.1.0 has no usable scalar
    * combinator (docs/ANORM.md traps 8–10), so single-column observation
    * reads bypass Anorm rather than fight its `Column[T]` typeclass.
    *
    * SQLite boxes every INTEGER as `java.lang.Integer`, so `Long` reads
    * widen through `Number.longValue()` instead of casting.
    */
  def query[T: ClassTag](conn: java.sql.Connection, sqlText: String): List[T] =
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
              (if ( summon[ClassTag[T]].runtimeClass == classOf[Long] ||
                    summon[ClassTag[T]].runtimeClass == classOf[java.lang.Long]
               )
                 n.longValue()
               else n.intValue())
                .asInstanceOf[T]
            case other => other.asInstanceOf[T])
        out.result()
      finally rs.close()
    finally stmt.close()

  // --- posting fixture ---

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