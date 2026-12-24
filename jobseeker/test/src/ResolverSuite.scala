import utest.*

import jobseeker.core.*
import jobseeker.dedupe.{DedupeKey, Resolver}
import jobseeker.persistence.{DB, PostingCodec}

import java.time.Instant
import java.util.concurrent.Executors

import scala.reflect.ClassTag
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration.*

/** Tests for `Resolver`, written against its Scaladoc and the resolve
  * protocol documented in `docs/CACHE_SCHEMA.md` section 5.
  *
  * The resolve pass is the first DB-touching object, so its tests run
  * against private `:memory:` databases via `DB(CacheConfig())` + `init()`,
  * following the `PostingCodecSuite` pattern: every operation is awaited,
  * observations run through the keep-alive connection returned by
  * `freshDb`, and writes for fixture setup are committed on the raw
  * connection.
  */
object ResolverSuite extends TestSuite:
  val Timeout = 10.seconds
  given ExecutionContext = ExecutionContext.fromExecutor(Executors.newFixedThreadPool(4))

  def await[A](f: Future[A]): A = Await.result(f, Timeout)

  val tests = Tests:

    // --- winner selection: fullest wins ---

    test("the fullest row wins and losers are superseded"):
      // Per section 5 step 2: order by detail_score DESC, detail_bonus
      // DESC, posting_id ASC; the first row is the winner.
      val (keeper, db) = freshDb()
      try
        await(db.init())
        val winner = insert(
          keeper,
          posting(stableId = Vector.fill(32)(1.toByte), description = "a long " * 200))
        val loser = insert(
          keeper,
          posting(stableId = Vector.fill(32)(2.toByte), description = "short"))
        val resolver = Resolver(db)
        await(resolver.resolveBlock(DedupeKey(posting()), window = 3))
        assert(status(keeper, winner) == "active")
        assert(status(keeper, loser) == "superseded")
        assert(supersededBy(keeper, loser) == Some(winner.toInt))
      finally
        db.close()
        keeper.close()

    test("the posting_id tie-break picks the lowest id on equal scores"):
      // Two rows with identical scores: posting_id ASC decides, so the
      // earlier-inserted row wins.
      val (keeper, db) = freshDb()
      try
        await(db.init())
        val first = insert(keeper, posting(stableId = Vector.fill(32)(1.toByte), description = "same"))
        val second = insert(keeper, posting(stableId = Vector.fill(32)(2.toByte), description = "same"))
        val resolver = Resolver(db)
        await(resolver.resolveBlock(DedupeKey(posting()), window = 3))
        assert(status(keeper, first) == "active")
        assert(status(keeper, second) == "superseded")
        assert(supersededBy(keeper, second) == Some(first.toInt))
      finally
        db.close()
        keeper.close()

    // --- the pass leaves no row in pending ---

    test("resolving leaves no row in pending"):
      // Per section 6: the resolve pass leaves no row in `pending`; every
      // row it read ends active or superseded.
      val (keeper, db) = freshDb()
      try
        await(db.init())
        val a = insert(keeper, posting(stableId = Vector.fill(32)(1.toByte)), status = "pending")
        val b = insert(keeper, posting(stableId = Vector.fill(32)(2.toByte)), status = "pending")
        val resolver = Resolver(db)
        await(resolver.resolveBlock(DedupeKey(posting()), window = 3))
        assert(status(keeper, a) != "pending")
        assert(status(keeper, b) != "pending")
        assert(Set(status(keeper, a), status(keeper, b)) == Set("active", "superseded"))
      finally
        db.close()
        keeper.close()

    test("a lone pending row resolves to active"):
      // A block of one: the row is its own winner and goes back active.
      val (keeper, db) = freshDb()
      try
        await(db.init())
        val only = insert(keeper, posting(), status = "pending")
        val resolver = Resolver(db)
        await(resolver.resolveBlock(DedupeKey(posting()), window = 3))
        assert(status(keeper, only) == "active")
      finally
        db.close()
        keeper.close()

    // --- merge: best values are inherited by the winner ---

    test("the winner inherits the loser's longer description"):
      // Per 4.4 the winner keeps its identity and inherits the best value
      // per field; the fuller row wins on score, but the short-description
      // row's longer text is inherited when it is longer.
      val (keeper, db) = freshDb()
      try
        await(db.init())
        val winner = insert(
          keeper,
          posting(
            stableId = Vector.fill(32)(1.toByte),
            description = "short",
            compensation = Compensation.Unlisted))
        val loser = insert(
          keeper,
          posting(
            stableId = Vector.fill(32)(2.toByte),
            description = "a much longer description of the job"))
        val resolver = Resolver(db)
        await(resolver.resolveBlock(DedupeKey(posting()), window = 3))
        assert(title(keeper, winner) == "Developer")
        assert(description(keeper, winner) == "a much longer description of the job")
        assert(status(keeper, loser) == "superseded")
      finally
        db.close()
        keeper.close()

    test("the winner keeps its own stable_id and raw_text"):
      // Per 4.4: identity fields describe the row that produced them and
      // are never merged.
      val (keeper, db) = freshDb()
      try
        await(db.init())
        val winner = insert(keeper, posting(stableId = Vector.fill(32)(1.toByte)))
        insert(keeper, posting(stableId = Vector.fill(32)(2.toByte)))
        val resolver = Resolver(db)
        await(resolver.resolveBlock(DedupeKey(posting()), window = 3))
        assert(stableId(keeper, winner) == Vector.fill(32)(1.toByte).toArray.toVector)
        assert(rawText(keeper, winner) == "fixture raw text")
      finally
        db.close()
        keeper.close()

    // --- the window: pairs outside it stay their own rows ---

    test("a pair outside the window does not supersede"):
      // Both dated, more than window days apart: the pair is not a
      // repost, so both rows stay active.
      val (keeper, db) = freshDb()
      try
        await(db.init())
        val a = insert(
          keeper,
          posting(
            stableId = Vector.fill(32)(1.toByte),
            publishDate = Some(Instant.ofEpochSecond(1700000000))))
        val b = insert(
          keeper,
          posting(
            stableId = Vector.fill(32)(2.toByte),
            publishDate = Some(Instant.ofEpochSecond(1700000000 + 5 * 86400L))))
        val resolver = Resolver(db)
        await(resolver.resolveBlock(DedupeKey(posting()), window = 3))
        assert(status(keeper, a) == "active")
        assert(status(keeper, b) == "active")
      finally
        db.close()
        keeper.close()

    test("a pair inside the window resolves through the block"):
      // Both dated within the window: the pair is a repost and resolves.
      val (keeper, db) = freshDb()
      try
        await(db.init())
        val a = insert(
          keeper,
          posting(
            stableId = Vector.fill(32)(1.toByte),
            publishDate = Some(Instant.ofEpochSecond(1700000000)),
            description = "a long " * 200))
        val b = insert(
          keeper,
          posting(
            stableId = Vector.fill(32)(2.toByte),
            publishDate = Some(Instant.ofEpochSecond(1700000000 + 2 * 86400L))))
        val resolver = Resolver(db)
        await(resolver.resolveBlock(DedupeKey(posting()), window = 3))
        // Both rows resolve: a is the fuller winner, b is superseded.
        assert(status(keeper, a) == "active")
        assert(status(keeper, b) == "superseded")
        assert(supersededBy(keeper, b) == Some(a.toInt))
      finally
        db.close()
        keeper.close()

    test("an undated row matches a dated row unconditionally"):
      // Per 4.3: a null side matches any dated row, so the pair resolves
      // even though the window cannot bound it.
      val (keeper, db) = freshDb()
      try
        await(db.init())
        val dated = insert(
          keeper,
          posting(
            stableId = Vector.fill(32)(1.toByte),
            publishDate = Some(Instant.ofEpochSecond(1700000000))))
        val undated = insert(
          keeper,
          posting(stableId = Vector.fill(32)(2.toByte), publishDate = None))
        val resolver = Resolver(db)
        await(resolver.resolveBlock(DedupeKey(posting()), window = 2))
        assert(status(keeper, dated) != "pending")
        assert(status(keeper, undated) != "pending")
        assert(
          Set(status(keeper, dated), status(keeper, undated)) == Set("active", "superseded"))
      finally
        db.close()
        keeper.close()

    test("two undated rows match each other unbounded"):
      // Per 4.3: both sides null matches unconditionally.
      val (keeper, db) = freshDb()
      try
        await(db.init())
        val a = insert(keeper, posting(stableId = Vector.fill(32)(1.toByte), publishDate = None))
        val b = insert(keeper, posting(stableId = Vector.fill(32)(2.toByte), publishDate = None))
        val resolver = Resolver(db)
        await(resolver.resolveBlock(DedupeKey(posting()), window = 2))
        assert(
          Set(status(keeper, a), status(keeper, b)) == Set("active", "superseded"))
      finally
        db.close()
        keeper.close()

  // --- keys that differ are not a block ---

    // --- the connection-passing variant ---

    test("resolveBlockOn resolves a block on the caller's connection"):
      // Per its Scaladoc: identical behavior to resolveBlock — fullest
      // wins, losers superseded — but run on a connection the caller
      // holds, with no transaction of its own. The caller commits after.
      val (keeper, db) = freshDb()
      try
        await(db.init())
        val winner = insert(
          keeper,
          posting(stableId = Vector.fill(32)(1.toByte), description = "a long " * 200))
        val loser = insert(keeper, posting(stableId = Vector.fill(32)(2.toByte), description = "short"))
        val resolver = Resolver(db)
        // The resolve runs inside the caller's transaction on the raw
        // connection; nothing is visible until the caller commits.
        resolver.resolveBlockOn(keeper, DedupeKey(posting()), window = 3)
        assert(status(keeper, winner) == "active")
        assert(status(keeper, loser) == "superseded")
        assert(supersededBy(keeper, loser) == Some(winner.toInt))
        keeper.commit()
        assert(status(keeper, winner) == "active")
        assert(status(keeper, loser) == "superseded")
      finally
        db.close()
        keeper.close()

    test("resolveBlockOn leaves no row in pending"):
      // Per its Scaladoc: same guarantee as resolveBlock — every row it
      // read ends active or superseded.
      val (keeper, db) = freshDb()
      try
        await(db.init())
        val a = insert(keeper, posting(stableId = Vector.fill(32)(1.toByte)), status = "pending")
        val b = insert(keeper, posting(stableId = Vector.fill(32)(2.toByte)), status = "pending")
        val resolver = Resolver(db)
        resolver.resolveBlockOn(keeper, DedupeKey(posting()), window = 3)
        assert(status(keeper, a) != "pending")
        assert(status(keeper, b) != "pending")
        assert(Set(status(keeper, a), status(keeper, b)) == Set("active", "superseded"))
        keeper.commit()
      finally
        db.close()
        keeper.close()

    test("resolveBlockOn inherits the caller's rollback"):
      // Per its Scaladoc: the caller is responsible for the connection's
      // transaction scope; an exception propagates to the caller, which
      // rolls its own transaction back. A rollback on the keep-alive
      // connection undoes the resolve's writes.
      val (keeper, db) = freshDb()
      try
        await(db.init())
        val a = insert(keeper, posting(stableId = Vector.fill(32)(1.toByte)))
        val b = insert(keeper, posting(stableId = Vector.fill(32)(2.toByte)))
        // A fresh transaction on the keep-alive connection: the fixture
        // inserts above are committed, so the resolve's writes ride a
        // transaction of their own that the rollback can undo.
        keeper.setAutoCommit(false)
        val resolver = Resolver(db)
        resolver.resolveBlockOn(keeper, DedupeKey(posting()), window = 3)
        // Before commit, on the same connection the resolve already sees
        // its writes; a rollback undoes the whole transaction, fixture
        // inserts included — the rows are gone, which is exactly the
        // caller-owns-the-scope guarantee: nothing the resolve wrote
        // survives.
        assert(status(keeper, b) == "superseded")
        keeper.rollback()
        assert(
          query[Long](keeper, "SELECT COUNT(*) FROM job_postings").head == 0L)
      finally
        db.close()
        keeper.close()


    test("rows on different dedupe keys do not interact"):
      // The block is keyed on dedupe_key alone; a row whose company
      // differs never enters the block, whatever its status.
      val (keeper, db) = freshDb()
      try
        await(db.init())
        val acme = insert(keeper, posting(stableId = Vector.fill(32)(1.toByte), company = "Acme"))
        val other = insert(
          keeper,
          posting(stableId = Vector.fill(32)(2.toByte), company = "Acme Robotics"),
          status = "pending")
        val resolver = Resolver(db)
        await(resolver.resolveBlock(DedupeKey(posting(company = "Acme")), window = 3))
        assert(status(keeper, acme) == "active")
        assert(status(keeper, other) == "pending")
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
  // handed back by freshDb. Await every resolver operation before
  // observing; the helpers run synchronously on the same connection the
  // manager is using.

  def insert(
      conn: java.sql.Connection,
      posting: JobPosting,
      status: String = "active"
  ): Long =
    // Ensure the source exists; sources carries UNIQUE(tag).
    val sourceId = source(conn, posting.source)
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
      stmt.setLong(24, sourceId)
      stmt.setString(25, row.dedupeKey)
      row.publishedEpoch.foreach(v => stmt.setLong(26, v))
      stmt.setInt(27, row.detailScore)
      stmt.setInt(28, row.detailBonus)
      stmt.setString(29, status)
      stmt.setString(29, status)
      stmt.executeUpdate()
      query[Long](conn, "SELECT MAX(posting_id) FROM job_postings").head
    finally
      stmt.close()

  def source(conn: java.sql.Connection, tag: SourceTag): Long =
    tag match
      case SourceTag.Adzuna(t) =>
        upsertSource(conn, kind = "adzuna", tag = t, address = None, url = None)
      case SourceTag.Remotely(t) =>
        upsertSource(conn, kind = "remotely", tag = t, address = None, url = None)
      case other => throw UnsupportedOperationException(s"fixture source: $other")

  def upsertSource(
      conn: java.sql.Connection,
      kind: String,
      tag: String,
      address: Option[String],
      url: Option[String]
  ): Long =
    query[Long](
      conn,
      s"SELECT source_id FROM sources WHERE tag = '${tag.replace("'", "''")}'"
    ).headOption.getOrElse:
      conn.createStatement().executeUpdate(
        s"""INSERT INTO sources (kind, tag, address, url)
           |VALUES ('${kind.replace("'", "''")}',
           |        '${tag.replace("'", "''")}',
           |        ${address.map(a => s"'${a.replace("'", "''")}'").getOrElse("NULL")},
           |        ${url.map(u => s"'${u.replace("'", "''")}'").getOrElse("NULL")})""".stripMargin)
      query[Long](conn, s"SELECT MAX(source_id) FROM sources").head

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

  def description(conn: java.sql.Connection, postingId: Long): String =
    query[String](conn, s"SELECT description FROM job_postings WHERE posting_id = $postingId").head

  def stableId(conn: java.sql.Connection, postingId: Long): Vector[Byte] =
    // SQLite hands BLOBs back as byte arrays, so the observation widens
    // through Array rather than casting to Vector.
    query[Array[Byte]](
      conn,
      s"SELECT stable_id FROM job_postings WHERE posting_id = $postingId"
    ).head.toVector

  def rawText(conn: java.sql.Connection, postingId: Long): String =
    new String(
      query[Array[Byte]](
        conn,
        s"SELECT raw_text FROM job_postings WHERE posting_id = $postingId"
      ).head.toArray)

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
      source = SourceTag.Adzuna("fixture-tag"),
      stableId = stableId,
      title = title,
      jobPostUrl = jobPostUrl,
      publishDate = publishDate
    )