import utest.*

import jobseeker.core.*
import jobseeker.persistence.{CachedPosting, DB, MissingPayload, PostingCodec, UnknownToken}

import java.time.Instant
import java.util.concurrent.Executors

import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration.*

/** Tests for `PostingCodec`, written against its Scaladoc and the design
  * principles documented in `docs/CACHE_SCHEMA.md` sections 2 and 3.
  *
  * Two layers:
  *   - Pure mapping tests: tokens both directions, no database involved.
  *   - Round-trip tests through a real in-memory SQLite database via `DB`
  *     and the schema script, so BLOB handling is validated against the
  *     actual schema rather than assumed.
  */
object PostingCodecSuite extends TestSuite:
  val Timeout = 10.seconds
  given ExecutionContext = ExecutionContext.fromExecutor(Executors.newFixedThreadPool(4))

  def await[A](f: Future[A]): A = Await.result(f, Timeout)

  val tests = Tests:

    // --- write direction: token mapping (principle 2) ---

    test("attendance maps to lowercase tokens"):
      assert(PostingCodec.write(posting(attendance = Attendance.OnSite)).attendance == "onsite")
      assert(PostingCodec.write(posting(attendance = Attendance.Hybrid)).attendance == "hybrid")
      assert(PostingCodec.write(posting(attendance = Attendance.Remote)).attendance == "remote")

    test("job type maps to tokens with payload nullity per variant"):
      val full = PostingCodec.write(posting(jobType = JobType.FullTime))
      assert(full.jobType == "fulltime")
      assert(full.contractTerm.isEmpty)
      assert(full.contractUnits.isEmpty)

      val contract = PostingCodec.write(
        posting(jobType = JobType.Contract(6, ContractTermUnit.Months)))
      assert(contract.jobType == "contract")
      assert(contract.contractTerm == Some(6))
      assert(contract.contractUnits == Some("months"))

    test("contract term units map to tokens"):
      for (unit, token) <- Seq(
        ContractTermUnit.Days -> "days",
        ContractTermUnit.Weeks -> "weeks",
        ContractTermUnit.Months -> "months",
        ContractTermUnit.Years -> "years"
      ) do
        val row = PostingCodec.write(
          posting(jobType = JobType.Contract(1, unit)))
        assert(row.contractUnits == Some(token))

    test("compensation maps to tokens with payload nullity per variant"):
      val unlisted = PostingCodec.write(posting(compensation = Compensation.Unlisted))
      assert(unlisted.compKind == "unlisted")
      assert(unlisted.compUsd.isEmpty)
      assert(unlisted.compMinUsd.isEmpty)
      assert(unlisted.compMaxUsd.isEmpty)

      val wage = PostingCodec.write(posting(compensation = Compensation.Wage(30)))
      assert(wage.compKind == "wage")
      assert(wage.compUsd == Some(30))

      val salary = PostingCodec.write(posting(compensation = Compensation.Salary(90000)))
      assert(salary.compKind == "salary")
      assert(salary.compUsd == Some(90000))

      val bounded = PostingCodec.write(
        posting(compensation = Compensation.SalaryBounded(80000, 120000)))
      assert(bounded.compKind == "bounded")
      assert(bounded.compUsd.isEmpty)
      assert(bounded.compMinUsd == Some(80000))
      assert(bounded.compMaxUsd == Some(120000))

    test("location maps to tokens with payload nullity per variant"):
      val online = PostingCodec.write(posting(location = Online("https://acme.com")))
      assert(online.locationKind == "online")
      assert(online.locationUrl == Some("https://acme.com"))
      assert(online.city.isEmpty)
      assert(online.country.isEmpty)

      val place = PostingCodec.write(posting(
        location = Place("Portland", Jurisdiction.State("Oregon"), Country.US)))
      assert(place.locationKind == "place")
      assert(place.locationUrl.isEmpty)
      assert(place.city == Some("Portland"))
      assert(place.jurKind == Some("state"))
      assert(place.jurName == Some("Oregon"))
      assert(place.country == Some("us"))

    test("not_applicable jurisdiction has no jur_name"):
      val row = PostingCodec.write(posting(
        location = Place("Rotterdam", Jurisdiction.NotApplicable, Country.UK)))
      assert(row.jurKind == Some("not_applicable"))
      assert(row.jurName.isEmpty)

    test("country maps to lowercase tokens"):
      // The country column belongs to the Place location; the fixture's
      // default location carries Country.US, so vary the location itself.
      assert(PostingCodec.write(posting(
        location = Place("Portland", Jurisdiction.State("Oregon"), Country.US)
      )).country == Some("us"))
      assert(PostingCodec.write(posting(
        location = Place("London", Jurisdiction.Country("England"), Country.UK)
      )).country == Some("uk"))
      assert(PostingCodec.write(posting(
        location = Place("Toronto", Jurisdiction.Province("Ontario"), Country.CA)
      )).country == Some("ca"))

    // --- write direction: derived columns ---

    test("dedupe_key comes from DedupeKey"):
      val p = posting(company = "Acme, Inc.", title = "Developer")
      assert(PostingCodec.write(p).dedupeKey == jobseeker.dedupe.DedupeKey(p))

    test("published_epoch is Unix epoch seconds, or null when undated"):
      val dated = PostingCodec.write(
        posting(publishDate = Some(Instant.ofEpochSecond(1700000000))))
      assert(dated.publishedEpoch == Some(1700000000L))
      assert(PostingCodec.write(posting(publishDate = None)).publishedEpoch.isEmpty)

    test("detail_score counts populated fields plus bonuses"):
      // A posting with attendance, compensation, job type, location, and
      // publish date all defined scores 5: the count plus the bonus for
      // each defined field.
      val full = PostingCodec.write(posting())
      assert(full.detailScore == 5)
      // An undated posting loses the publish-date bonus.
      val undated = PostingCodec.write(posting(publishDate = None))
      assert(undated.detailScore == 4)

    test("detail_bonus is description length per 1000, floored"):
      assert(PostingCodec.write(posting(description = "x" * 999)).detailBonus == 0)
      assert(PostingCodec.write(posting(description = "x" * 1000)).detailBonus == 1)
      assert(PostingCodec.write(posting(description = "x" * 2500)).detailBonus == 2)

    // --- read direction: token matching ---

    test("readPosting reconstructs the posting from tokens"):
      val p = posting()
      val row = PostingCodec.write(p)
      val reconstructed = PostingCodec.readPosting(rowValues(row, p.source))
      assert(reconstructed.attendance == p.attendance)
      assert(reconstructed.compensation == p.compensation)
      assert(reconstructed.jobType == p.jobType)
      assert(reconstructed.location == p.location)
      assert(reconstructed.hiringCompany == p.hiringCompany)
      assert(reconstructed.title == p.title)
      assert(reconstructed.publishDate == p.publishDate)

    test("readPosting reconstructs every jurisdiction variant"):
      for jurisdiction <- Seq(
        Jurisdiction.NotApplicable,
        Jurisdiction.State("Oregon"),
        Jurisdiction.Territory("Guam"),
        Jurisdiction.Province("Ontario"),
        Jurisdiction.Country("Wales")
      ) do
        val row = PostingCodec.write(posting(
          location = Place("City", jurisdiction, Country.US)))
        val reconstructed =
          PostingCodec.readPosting(rowValues(row, SourceTag.Adzuna("tag")))
        assert(reconstructed.location == Place("City", jurisdiction, Country.US))

    test("readPosting reconstructs publishDate as an Instant"):
      val row = PostingCodec.write(
        posting(publishDate = Some(Instant.ofEpochSecond(1700000000))))
      val reconstructed = PostingCodec.readPosting(rowValues(row, SourceTag.Adzuna("tag")))
      assert(reconstructed.publishDate == Some(Instant.ofEpochSecond(1700000000)))

    test("an unknown token fails with UnknownToken"):
      val values = rowValues(
        PostingCodec.write(posting()).copy(attendance = "onsit"),
        SourceTag.Adzuna("tag"))
      val ex = intercept[UnknownToken](PostingCodec.readPosting(values))
      assert(ex.column == "attendance")
      assert(ex.token == "onsit")

    test("a demanded payload that is null fails with MissingPayload"):
      val values = rowValues(
        PostingCodec.write(posting(compensation = Compensation.Wage(30)))
          .copy(compUsd = None),
        SourceTag.Adzuna("tag"))
      val ex = intercept[MissingPayload](PostingCodec.readPosting(values))
      assert(ex.column == "comp_usd")

    // --- round trip through a real in-memory database ---

    test("a posting round-trips through the schema losslessly"):
      val (keeper, db) = freshDb()
      try
        await(db.init())
        val p = posting(
          company = "Acme, Inc.",
          description = "Build things. " * 250,
          rawText = "raw \u0001 text with unusual bytes",
          stableId = Vector.tabulate(32)(i => (i + 1).toByte)
        )
        val row = PostingCodec.write(p)

        // Insert a source row, then the posting, through the managed connection.
        await(db.usingConnection: conn =>
          given java.sql.Connection = conn
          anorm.SQL("INSERT INTO sources (kind, tag) VALUES ('adzuna', 'tag')")
            .execute()
          insertPosting(row)
        )

        val cached = await(db.usingConnection: conn =>
          given java.sql.Connection = conn
          readCachedRow())

        assert(cached.posting == p)
        assert(cached.dedupeKey == row.dedupeKey)
        assert(cached.publishedEpoch == row.publishedEpoch)
        assert(cached.detailScore == row.detailScore)
        assert(cached.detailBonus == row.detailBonus)
        assert(cached.status == "active") // the schema default
      finally
        db.close()
        keeper.close()

    test("raw_text BLOB bytes survive the round trip"):
      // The docs chose BLOB over TEXT because rawText may contain bytes
      // SQLite TEXT mishandles; the round trip must preserve them.
      val (keeper, db) = freshDb()
      try
        await(db.init())
        val raw = "line\u0001\nclose\u0002 with control bytes"
        val row = PostingCodec.write(posting(rawText = raw))

        await(db.usingConnection: conn =>
          given java.sql.Connection = conn
          anorm.SQL("INSERT INTO sources (kind, tag) VALUES ('adzuna', 'tag')")
            .execute()
          insertPosting(row))

        val cached = await(db.usingConnection: conn =>
          given java.sql.Connection = conn
          readCachedRow())
        assert(cached.posting.rawText == raw)
      finally
        db.close()
        keeper.close()

    test("an undated posting round-trips with a null published_epoch"):
      val (keeper, db) = freshDb()
      try
        await(db.init())
        val row = PostingCodec.write(posting(publishDate = None))
        await(db.usingConnection: conn =>
          given java.sql.Connection = conn
          anorm.SQL("INSERT INTO sources (kind, tag) VALUES ('adzuna', 'tag')")
            .execute()
          insertPosting(row))
        val cached = await(db.usingConnection: conn =>
          given java.sql.Connection = conn
          readCachedRow())
        // The cached row's publishedEpoch reads back as None: the reader
        // observes through getObject, so a NULL column is null rather
        // than the JDBC getLong zero. The epoch-zero case below is what
        // distinguishes "null" from "1970".
        assert(cached.publishedEpoch.isEmpty)
        assert(cached.posting.publishDate.isEmpty)
      finally
        db.close()
        keeper.close()

    test("a dated posting at epoch zero round-trips as epoch zero"):
      // Distinguishes "null" from "1970" only if the reader handles the
      // NULL column correctly; the codec maps epoch 0 to Some(0L).
      val (keeper, db) = freshDb()
      try
        await(db.init())
        val row = PostingCodec.write(
          posting(publishDate = Some(Instant.ofEpochSecond(0))))
        await(db.usingConnection: conn =>
          given java.sql.Connection = conn
          anorm.SQL("INSERT INTO sources (kind, tag) VALUES ('adzuna', 'tag')")
            .execute()
          insertPosting(row))
        val cached = await(db.usingConnection: conn =>
          given java.sql.Connection = conn
          readCachedRow())
        assert(cached.posting.publishDate == Some(Instant.ofEpochSecond(0)))
      finally
        db.close()
        keeper.close()

    // --- Anorm row parsers ---

    test("rowParser reads a row into Row column values through Anorm"):
      val (keeper, db) = freshDb()
      try
        await(db.init())
        val p = posting(company = "Acme, Inc.")
        val row = PostingCodec.write(p)
        await(db.usingConnection: conn =>
          given java.sql.Connection = conn
          anorm.SQL("INSERT INTO sources (kind, tag) VALUES ('adzuna', 'tag')")
            .execute()
          insertPosting(row))
        val parsed = await(db.usingConnection: conn =>
          given java.sql.Connection = conn
          anorm.SQL(
            s"SELECT ${PostingCodec.rowColumns} FROM job_postings")
            .as[List[PostingCodec.Row]](PostingCodec.rowParser.*))
        assert(parsed.length == 1)
        val parsedRow = parsed.head
        assert(parsedRow.title == row.title)
        assert(parsedRow.stableId == row.stableId)
        assert(parsedRow.rawText == row.rawText)
        assert(parsedRow.dedupeKey == row.dedupeKey)
        assert(parsedRow.publishedEpoch == row.publishedEpoch)
        assert(parsedRow.detailScore == row.detailScore)
        assert(parsedRow.detailBonus == row.detailBonus)
      finally
        db.close()
        keeper.close()

    test("rowParser reads NULL columns as None"):
      val (keeper, db) = freshDb()
      try
        await(db.init())
        val row = PostingCodec.write(posting(publishDate = None))
        await(db.usingConnection: conn =>
          given java.sql.Connection = conn
          anorm.SQL("INSERT INTO sources (kind, tag) VALUES ('adzuna', 'tag')")
            .execute()
          insertPosting(row))
        val parsed = await(db.usingConnection: conn =>
          given java.sql.Connection = conn
          anorm.SQL(
            s"SELECT ${PostingCodec.rowColumns} FROM job_postings")
            .as[List[PostingCodec.Row]](PostingCodec.rowParser.*))
        assert(parsed.head.publishedEpoch.isEmpty)
        assert(parsed.head.contractTerm.isEmpty)
        assert(parsed.head.compUsd.isEmpty)
      finally
        db.close()
        keeper.close()

    test("cachedRowParser reconstructs the posting and source tag through Anorm"):
      val (keeper, db) = freshDb()
      try
        await(db.init())
        val p = posting()
        val row = PostingCodec.write(p)
        await(db.usingConnection: conn =>
          given java.sql.Connection = conn
          anorm.SQL("INSERT INTO sources (kind, tag) VALUES ('adzuna', 'tag')")
            .execute()
          insertPosting(row))
        val cached = await(db.usingConnection: conn =>
          given java.sql.Connection = conn
          anorm.SQL(
            s"""SELECT ${PostingCodec.rowColumns},
               |  posting_id, status, superseded_by, kind, tag
               |FROM job_postings JOIN sources
               |  ON job_postings.source_id = sources.source_id""".stripMargin)
            .as[List[PostingCodec.CachedRow]](PostingCodec.cachedRowParser.*))
        assert(cached.length == 1)
        val parsedRow = cached.head
        val parsed = PostingCodec.readCached(parsedRow)
        assert(parsed.posting == p)
        assert(parsedRow.values.source == SourceTag.Adzuna("tag"))
        assert(parsedRow.status == "active")
        assert(parsedRow.supersededBy.isEmpty)
        assert(parsedRow.postingId > 0)
      finally
        db.close()
        keeper.close()

  // --- isolation helper ---

  def freshDb(): (java.sql.Connection, DB) =
    val db = DB(CacheConfig()) // use private :memory: DB for tests
    await(db.usingConnection(conn => (conn, db)))

  // --- row access helpers ---
  // Observations run on the keep-alive connection handed back by freshDb.
  // Await every database operation before observing; the helpers run
  // synchronously on the same connection the manager is using.

  def insertPosting(row: PostingCodec.Row)(using java.sql.Connection): Unit =
    val conn = summon[java.sql.Connection]
    val columns = Seq(
      "stable_id", "title", "description", "job_post_url", "raw_text",
      "attendance", "job_type", "contract_term", "contract_units",
      "comp_kind", "comp_usd", "comp_min_usd", "comp_max_usd",
      "location_kind", "location_url", "city", "jur_kind", "jur_name", "country",
      "company_name", "company_business", "company_website", "company_country",
      "source_id", "dedupe_key", "published_epoch", "detail_score", "detail_bonus"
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
      stmt.setInt(24, 1) // source_id of the seeded adzuna source
      stmt.setString(25, row.dedupeKey)
      row.publishedEpoch.foreach(v => stmt.setLong(26, v))
      stmt.setInt(27, row.detailScore)
      stmt.setInt(28, row.detailBonus)
      stmt.execute()
    finally stmt.close()

  def readCachedRow()(using java.sql.Connection): CachedPosting =
    val conn = summon[java.sql.Connection]
    val rs = conn.createStatement().executeQuery(
      """SELECT posting_id, stable_id, title, description, job_post_url, raw_text,
        |  attendance, job_type, contract_term, contract_units,
        |  comp_kind, comp_usd, comp_min_usd, comp_max_usd,
        |  location_kind, location_url, city, jur_kind, jur_name, country,
        |  company_name, company_business, company_website, company_country,
        |  dedupe_key, published_epoch, detail_score, detail_bonus, status, superseded_by
        |FROM job_postings""".stripMargin)
    try
      if !rs.next() then throw RuntimeException("no rows")
      val stableId = rs.getBytes(2).toVector
      val rawText = rs.getBytes(6).toVector
      val values = PostingCodec.RowValues(
        stableId = stableId,
        title = rs.getString(3),
        description = rs.getString(4),
        jobPostUrl = rs.getString(5),
        rawText = rawText,
        attendance = rs.getString(7),
        jobType = rs.getString(8),
        contractTerm = optInt(rs, 9),
        contractUnits = optString(rs, 10),
        compKind = rs.getString(11),
        compUsd = optInt(rs, 12),
        compMinUsd = optInt(rs, 13),
        compMaxUsd = optInt(rs, 14),
        locationKind = rs.getString(15),
        locationUrl = optString(rs, 16),
        city = optString(rs, 17),
        jurKind = optString(rs, 18),
        jurName = optString(rs, 19),
        country = optString(rs, 20),
        companyName = rs.getString(21),
        companyBusiness = rs.getString(22),
        companyWebsite = rs.getString(23),
        companyCountry = rs.getString(24),
        publishedEpoch = optLong(rs, 26),
        source = SourceTag.Adzuna("tag")
      )
      PostingCodec.readCached(PostingCodec.CachedRow(
        postingId = rs.getLong(1),
        values = values,
        dedupeKey = rs.getString(25),
        publishedEpoch = optLong(rs, 26),
        detailScore = rs.getInt(27),
        detailBonus = rs.getInt(28),
        status = rs.getString(29),
        supersededBy = optLong(rs, 30)
      ))
    finally rs.close()

  def optInt(rs: java.sql.ResultSet, idx: Int): Option[Int] =
    Option(rs.getObject(idx)).map(_.asInstanceOf[Number].intValue())

  def optLong(rs: java.sql.ResultSet, idx: Int): Option[Long] =
    Option(rs.getObject(idx)).map(_.asInstanceOf[Number].longValue())

  def optString(rs: java.sql.ResultSet, idx: Int): Option[String] =
    Option(rs.getString(idx))

  // --- posting fixture ---

  def rowValues(row: PostingCodec.Row, source: SourceTag): PostingCodec.RowValues =
    PostingCodec.RowValues(
      stableId = row.stableId,
      title = row.title,
      description = row.description,
      jobPostUrl = row.jobPostUrl,
      rawText = row.rawText,
      attendance = row.attendance,
      jobType = row.jobType,
      contractTerm = row.contractTerm,
      contractUnits = row.contractUnits,
      compKind = row.compKind,
      compUsd = row.compUsd,
      compMinUsd = row.compMinUsd,
      compMaxUsd = row.compMaxUsd,
      locationKind = row.locationKind,
      locationUrl = row.locationUrl,
      city = row.city,
      jurKind = row.jurKind,
      jurName = row.jurName,
      country = row.country,
      companyName = row.companyName,
      companyBusiness = row.companyBusiness,
      companyWebsite = row.companyWebsite,
      companyCountry = row.companyCountry,
      publishedEpoch = row.publishedEpoch,
      source = source
    )

  def posting(
      attendance: Attendance = Attendance.OnSite,
      compensation: Compensation = Compensation.Unlisted,
      description: String = "A job.",
      company: String = "Acme",
      country: Country = Country.US,
      jobType: JobType = JobType.FullTime,
      location: Location = Place("Portland", Jurisdiction.State("Oregon"), Country.US),
      rawText: String = "raw text",
      publishDate: Option[Instant] = Some(Instant.ofEpochSecond(1700000000)),
      stableId: Vector[Byte] = Vector.fill(32)(7.toByte),
      title: String = "Developer"
  ): JobPosting =
    JobPosting(
      attendance = attendance,
      compensation = compensation,
      description = description,
      hiringCompany = Company(company, "biotech", "https://acme.com", country),
      jobType = jobType,
      location = location,
      rawText = rawText,
      source = SourceTag.Adzuna("tag"),
      stableId = stableId,
      title = title,
      jobPostUrl = "https://acme.com/jobs/1",
      publishDate = publishDate
    )