package jobseeker.persistence

import anorm.*
import jobseeker.core.*
import jobseeker.dedupe.DedupeKey

import java.time.Instant

/** A stored row's cache-only fields alongside the posting it carries.
  *
  * `JobPosting` does not carry these fields — they belong to the cache, not
  * the model — but the resolve pass of the batch protocol needs them back:
  * it orders on `detailScore`/`detailBonus`, checks the window on
  * `publishedEpoch`, and links losers to winners via `supersededBy`.
  *
  * @param postingId
  *   The row's `posting_id`; the final tie-break of fullest-wins
  * @param posting
  *   The `JobPosting` reconstructed from the row
  * @param dedupeKey
  *   The canonical `company \u001f title` key grouping the row into its block
  * @param publishedEpoch
  *   Unix epoch seconds from `published_epoch`, or null when undated
  * @param detailScore
  *   Populated-field count plus bonuses, per DEDUPLICATION.md section 6
  *   (CACHE_SCHEMA.md 4.4)
  * @param detailBonus
  *   `description.length / 1000` floored, as tie-break
  * @param status
  *   `active`, `pending`, or `superseded`
  * @param supersededBy
  *   The winning `posting_id` when `status` is `superseded`, else null
  */
case class CachedPosting(
    postingId: Long,
    posting: JobPosting,
    dedupeKey: String,
    publishedEpoch: Option[Long],
    detailScore: Int,
    detailBonus: Int,
    status: String,
    supersededBy: Option[Long]
)

/** Row codec mapping `JobPosting` to and from `job_postings` columns, per
  * `docs/CACHE_SCHEMA.md` sections 2 and 3.
  *
  * The codec is a completely pure object — no database handle, no statements.
  * Statements are written per-user (design principle: database activity lives
  * strictly in the objects that need it); this object only translates.
  *
  * Design principles honored here:
  *   - Principle 1: a `JobPosting` is reconstructible from one row; the read
  *     path needs no joins.
  *   - Principle 2: storage tokens are decoupled from Scala case names — the
  *     database stores `onsite`, `fulltime`, `bounded`, `not_applicable`,
  *     never `OnSite`, `FullTime`, `SalaryBounded`, `NotApplicable`. Renaming
  *     a case in Scala does not corrupt existing rows. The mapping lives in
  *     exactly this object.
  *
  * BLOB handling: `stable_id` holds the raw `Vector[Byte]` and `raw_text`
  * holds UTF-8 bytes. UTF-8 encoding replaces unpaired surrogates with the
  * replacement character, so a `rawText` containing them does not round-trip
  * byte-exact; the docs chose BLOB over TEXT precisely because SQLite TEXT
  * mishandles such content, and this is the documented residual caveat.
  */
object PostingCodec:

  // --- storage tokens, decoupled from Scala case names (principle 2) ---

  private val attendanceTokens: Map[Attendance, String] = Map(
    Attendance.OnSite -> "onsite",
    Attendance.Hybrid -> "hybrid",
    Attendance.Remote -> "remote"
  )

  private val contractUnitTokens: Map[ContractTermUnit, String] = Map(
    ContractTermUnit.Days -> "days",
    ContractTermUnit.Weeks -> "weeks",
    ContractTermUnit.Months -> "months",
    ContractTermUnit.Years -> "years"
  )

  private val countryTokens: Map[Country, String] = Map(
    Country.US -> "us",
    Country.UK -> "uk",
    Country.CA -> "ca"
  )

  /** One row's worth of `job_postings` column values, ready to bind into an
    * INSERT. Cache-only columns the schema defaults (`status`,
    * `superseded_by`, `first_seen`, `posting_id`) are not here; the writer
    * supplies `source_id` from the posting's own `SourceTag`.
    *
    * @param stableId
    *   `stable_id` BLOB bytes
    * @param title
    *   `title`
    * @param description
    *   `description`
    * @param jobPostUrl
    *   `job_post_url`
    * @param rawText
    *   `raw_text` BLOB bytes
    * @param attendance
    *   `attendance` token
    * @param jobType
    *   `job_type` token
    * @param contractTerm
    *   `contract_term`, null unless `job_type` is `contract`
    * @param contractUnits
    *   `contract_units` token, null unless `job_type` is `contract`
    * @param compKind
    *   `comp_kind` token
    * @param compUsd
    *   `comp_usd`, null unless `comp_kind` is `wage` or `salary`
    * @param compMinUsd
    *   `comp_min_usd`, null unless `comp_kind` is `bounded`
    * @param compMaxUsd
    *   `comp_max_usd`, null unless `comp_kind` is `bounded`
    * @param locationKind
    *   `location_kind` token
    * @param locationUrl
    *   `location_url`, null unless `location_kind` is `online`
    * @param city
    *   `city`, null unless `location_kind` is `place`
    * @param jurKind
    *   `jur_kind` token, null unless `location_kind` is `place`
    * @param jurName
    *   `jur_name`, null unless `jur_kind` names a jurisdiction
    * @param country
    *   `country` token, null unless `location_kind` is `place`
    * @param companyName
    *   `company_name`
    * @param companyBusiness
    *   `company_business`
    * @param companyWebsite
    *   `company_website`
    * @param companyCountry
    *   `company_country` token
    * @param dedupeKey
    *   `dedupe_key`, computed via `DedupeKey`
    * @param publishedEpoch
    *   `published_epoch` in Unix epoch seconds, null when undated
    * @param detailScore
    *   `detail_score`
    * @param detailBonus
    *   `detail_bonus`
    */
  case class Row(
      stableId: Vector[Byte],
      title: String,
      description: String,
      jobPostUrl: String,
      rawText: Vector[Byte],
      attendance: String,
      jobType: String,
      contractTerm: Option[Int],
      contractUnits: Option[String],
      compKind: String,
      compUsd: Option[Int],
      compMinUsd: Option[Int],
      compMaxUsd: Option[Int],
      locationKind: String,
      locationUrl: Option[String],
      city: Option[String],
      jurKind: Option[String],
      jurName: Option[String],
      country: Option[String],
      companyName: String,
      companyBusiness: String,
      companyWebsite: String,
      companyCountry: String,
      dedupeKey: String,
      publishedEpoch: Option[Long],
      detailScore: Int,
      detailBonus: Int
  )

  /** Maps a posting onto its row columns.
    *
    * `dedupe_key` comes from `DedupeKey` and `detail_score`/`detail_bonus`
    * from [[detailScore]]/[[detailBonus]], so a row's score always matches
    * the rules declared here rather than drifting from them.
    *
    * @param posting
    *   The posting to map
    * @return
    *   The row's column values
    */
  def write(posting: JobPosting): Row =
    val jobTypeToken = posting.jobType match
      case JobType.FullTime => "fulltime"
      case JobType.Contract(_, _) => "contract"
    val (contractTerm, contractUnits) = posting.jobType match
      case JobType.FullTime => (None, None)
      case JobType.Contract(term, units) => (Some(term), Some(contractUnitTokens(units)))

    val (compKind, compUsd, compMinUsd, compMaxUsd) = posting.compensation match
      case Compensation.Unlisted => ("unlisted", None, None, None)
      case Compensation.Wage(usd) => ("wage", Some(usd), None, None)
      case Compensation.Salary(usd) => ("salary", Some(usd), None, None)
      case Compensation.SalaryBounded(min, max) =>
        ("bounded", None, Some(min), Some(max))

    val (locationKind, locationUrl, city, jurKind, jurName, countryToken) =
      posting.location match
        case Online(url) => ("online", Some(url), None, None, None, None)
        case Place(cityName, jurisdiction, countryEnum) =>
          val (jk, jn) = jurisdiction match
            case Jurisdiction.NotApplicable => (Some("not_applicable"), None)
            case Jurisdiction.State(name) => (Some("state"), Some(name))
            case Jurisdiction.Territory(name) => (Some("territory"), Some(name))
            case Jurisdiction.Province(name) => (Some("province"), Some(name))
            case Jurisdiction.Country(name) => (Some("country"), Some(name))
          ("place", None, Some(cityName), jk, jn, Some(countryTokens(countryEnum)))

    Row(
      stableId = posting.stableId,
      title = posting.title,
      description = posting.description,
      jobPostUrl = posting.jobPostUrl,
      rawText = posting.rawText.getBytes("UTF-8").toVector,
      attendance = attendanceTokens(posting.attendance),
      jobType = jobTypeToken,
      contractTerm = contractTerm,
      contractUnits = contractUnits,
      compKind = compKind,
      compUsd = compUsd,
      compMinUsd = compMinUsd,
      compMaxUsd = compMaxUsd,
      locationKind = locationKind,
      locationUrl = locationUrl,
      city = city,
      jurKind = jurKind,
      jurName = jurName,
      country = countryToken,
      companyName = posting.hiringCompany.name,
      companyBusiness = posting.hiringCompany.business,
      companyWebsite = posting.hiringCompany.website,
      companyCountry = countryTokens(posting.hiringCompany.country),
      dedupeKey = DedupeKey(posting),
      publishedEpoch = posting.publishDate.map(_.getEpochSecond),
      detailScore = detailScore(posting),
      detailBonus = detailBonus(posting)
    )

  // --- Anorm row parsers ---
  //
  // Parsers read columns by name, matching the schema's column names exactly.
  // They produce the same structures the write direction produces, so a row
  // read through Anorm feeds readPosting/readCached unchanged.
  //
  // Column access follows docs/ANORM.md: parsers are explicit parameters,
  // never givens. `Row.get` is package-private to anorm, so columns are
  // read through the row's public API instead — `Row.unapplySeq` yields
  // `asList`, where a NULL column is `None` when the column metadata says
  // nullable and the raw value otherwise. The queries select columns in
  // schema order, so each column is read by position with a small typed
  // helper; a wrong-type or missing column throws rather than defaulting.
  // There is no `anorm.parser` combinator in 3.1.0.

  /** The posting columns every row read selects, in schema order. The
    * parsers read positionally, so a query must select these columns in
    * exactly this order; exposed so callers and tests build matching
    * SELECT lists.
    */
  val rowColumns =
    """stable_id, title, description, job_post_url, raw_text,
      |attendance, job_type, contract_term, contract_units,
      |comp_kind, comp_usd, comp_min_usd, comp_max_usd,
      |location_kind, location_url, city, jur_kind, jur_name, country,
      |company_name, company_business, company_website, company_country,
      |dedupe_key, published_epoch, detail_score, detail_bonus""".stripMargin

  /** The source columns a cached-row read joins from `sources`. */
  private val sourceColumns = "source_id, kind, tag"

  /** Reads column `idx` as a non-null string. Nullable columns arrive
    * wrapped in `Some` through `asList`, so the wrapper is unwrapped here.
    */
  private def str(row: anorm.Row, idx: Int): String =
    row.asList(idx) match
      case s: String => s
      case Some(s: String) => s
      case other => throw ColumnTypeMismatch(idx, other)

  /** Reads column `idx` as an optional value; NULL is `None`. */
  private def opt[T](row: anorm.Row, idx: Int): Option[T] =
    row.asList(idx) match
      case None => None
      case Some(v: T @unchecked) => Some(v)
      case other => throw ColumnTypeMismatch(idx, other)

  /** Reads column `idx` as a non-null BLOB, as bytes, unwrapping `Some` as
    * [[str]] does.
    */
  private def blob(row: anorm.Row, idx: Int): Vector[Byte] =
    row.asList(idx) match
      case b: Array[Byte @unchecked] => b.toVector
      case Some(b: Array[Byte @unchecked]) => b.toVector
      case other => throw ColumnTypeMismatch(idx, other)

  /** Reads column `idx` as a non-null Int. Nullable columns arrive wrapped
    * in `Some` through `asList`, so the wrapper is unwrapped here; a NULL
    * demanded non-null is a schema violation surfaced as a mismatch.
    */
  private def int(row: anorm.Row, idx: Int): Int =
    row.asList(idx) match
      case n: Number => n.intValue()
      case Some(n: Number) => n.intValue()
      case other => throw ColumnTypeMismatch(idx, other)

  /** Reads column `idx` as a non-null Long, unwrapping `Some` as [[int]] does. */
  private def long(row: anorm.Row, idx: Int): Long =
    row.asList(idx) match
      case n: Number => n.longValue()
      case Some(n: Number) => n.longValue()
      case other => throw ColumnTypeMismatch(idx, other)

  /** Reads column `idx` as an optional Long. SQLite boxes INTEGER columns
    * as `Integer` regardless of the declared width, so the value is
    * widened through `Number` rather than cast.
    */
  private def optLong(row: anorm.Row, idx: Int): Option[Long] =
    row.asList(idx) match
      case None => None
      case Some(n: Number) => Some(n.longValue())
      case other => throw ColumnTypeMismatch(idx, other)

  /** Parses one `job_postings` row into [[Row]] column values. The query
    * must select [[rowColumns]] from `job_postings`, in that order.
    */
  val rowParser: RowParser[Row] = RowParser { row =>
    Success(Row(
      stableId = blob(row, 0),
      title = str(row, 1),
      description = str(row, 2),
      jobPostUrl = str(row, 3),
      rawText = blob(row, 4),
      attendance = str(row, 5),
      jobType = str(row, 6),
      contractTerm = opt[Int](row, 7),
      contractUnits = opt[String](row, 8),
      compKind = str(row, 9),
      compUsd = opt[Int](row, 10),
      compMinUsd = opt[Int](row, 11),
      compMaxUsd = opt[Int](row, 12),
      locationKind = str(row, 13),
      locationUrl = opt[String](row, 14),
      city = opt[String](row, 15),
      jurKind = opt[String](row, 16),
      jurName = opt[String](row, 17),
      country = opt[String](row, 18),
      companyName = str(row, 19),
      companyBusiness = str(row, 20),
      companyWebsite = str(row, 21),
      companyCountry = str(row, 22),
      dedupeKey = str(row, 23),
      publishedEpoch = optLong(row, 24),
      detailScore = int(row, 25),
      detailBonus = int(row, 26)
    ))
  }

  /** Parses one `job_postings` row plus its `sources` join into a
    * [[CachedRow]], reconstructing the `SourceTag` from the joined `kind`
    * and `tag` columns. The query must select [[rowColumns]] from
    * `job_postings` followed by `posting_id`, `status`, `superseded_by`,
    * and the `sources` `kind` and `tag` columns, in that order.
    *
    * Email and RSS tags carry extra fields (`address`, `url`) that this
    * parser does not reconstruct; the join selects only `kind` and `tag`,
    * sufficient for the Adzuna and Remotely tags the MVP ships.
    */
  val cachedRowParser: RowParser[CachedRow] = RowParser { row =>
    val base = rowParser(row) match
      case anorm.Success(r) => r
      case anorm.Error(err) => throw err.toFailure.exception
    Success(CachedRow(
      postingId = long(row, 27),
      values = PostingCodec.RowValues(
        stableId = base.stableId,
        title = base.title,
        description = base.description,
        jobPostUrl = base.jobPostUrl,
        rawText = base.rawText,
        attendance = base.attendance,
        jobType = base.jobType,
        contractTerm = base.contractTerm,
        contractUnits = base.contractUnits,
        compKind = base.compKind,
        compUsd = base.compUsd,
        compMinUsd = base.compMinUsd,
        compMaxUsd = base.compMaxUsd,
        locationKind = base.locationKind,
        locationUrl = base.locationUrl,
        city = base.city,
        jurKind = base.jurKind,
        jurName = base.jurName,
        country = base.country,
        companyName = base.companyName,
        companyBusiness = base.companyBusiness,
        companyWebsite = base.companyWebsite,
        companyCountry = base.companyCountry,
        publishedEpoch = base.publishedEpoch,
        source = sourceTag(str(row, 30), str(row, 31))
      ),
      dedupeKey = base.dedupeKey,
      publishedEpoch = base.publishedEpoch,
      detailScore = base.detailScore,
      detailBonus = base.detailBonus,
      status = str(row, 28),
      supersededBy = optLong(row, 29)
    ))
  }

  /** Reconstructs the `SourceTag` from a joined `sources` row's `kind` and
    * `tag` columns.
    */
  private def sourceTag(kind: String, tag: String): SourceTag = kind match
    case "adzuna" => SourceTag.Adzuna(tag)
    case "remotely" => SourceTag.Remotely(tag)
    case other => throw UnknownToken("sources.kind", other)

  /** Reconstructs a `JobPosting` from row column values.
    *
    * Every argument comes from one `job_postings` row; no joins are needed
    * (principle 1). Unknown tokens fail rather than defaulting: a row whose
    * discriminator this codec does not recognize means the schema and the
    * codec disagree, which is a bug to surface, not data to guess over.
    *
    * @param values
    *   The row's column values, as produced by [[readRow]] or bound by hand
    * @return
    *   The reconstructed posting
    */
  def readPosting(values: RowValues): JobPosting =
    JobPosting(
      attendance = attendance(values.attendance),
      compensation = compensation(
        values.compKind, values.compUsd, values.compMinUsd, values.compMaxUsd
      ),
      description = values.description,
      hiringCompany = Company(
        name = values.companyName,
        business = values.companyBusiness,
        website = values.companyWebsite,
        country = country(values.companyCountry)
      ),
      jobType = jobType(values.jobType, values.contractTerm, values.contractUnits),
      location = location(
        values.locationKind, values.locationUrl, values.city,
        values.jurKind, values.jurName, values.country
      ),
      rawText = new String(values.rawText.toArray, "UTF-8"),
      source = values.source,
      stableId = values.stableId,
      title = values.title,
      jobPostUrl = values.jobPostUrl,
      publishDate = values.publishedEpoch.map(Instant.ofEpochSecond)
    )

  /** Reconstructs a cached posting, carrying the row's cache-only fields.
    *
    * @param cached
    *   The row with its cache-only fields
    * @return
    *   The posting plus the fields the resolve pass needs
    */
  def readCached(cached: CachedRow): CachedPosting =
    CachedPosting(
      postingId = cached.postingId,
      posting = readPosting(cached.values),
      dedupeKey = cached.dedupeKey,
      publishedEpoch = cached.publishedEpoch,
      detailScore = cached.detailScore,
      detailBonus = cached.detailBonus,
      status = cached.status,
      supersededBy = cached.supersededBy
    )

  /** The posting columns of a row, without the cache-only fields.
    */
  case class RowValues(
      stableId: Vector[Byte],
      title: String,
      description: String,
      jobPostUrl: String,
      rawText: Vector[Byte],
      attendance: String,
      jobType: String,
      contractTerm: Option[Int],
      contractUnits: Option[String],
      compKind: String,
      compUsd: Option[Int],
      compMinUsd: Option[Int],
      compMaxUsd: Option[Int],
      locationKind: String,
      locationUrl: Option[String],
      city: Option[String],
      jurKind: Option[String],
      jurName: Option[String],
      country: Option[String],
      companyName: String,
      companyBusiness: String,
      companyWebsite: String,
      companyCountry: String,
      publishedEpoch: Option[Long],
      source: SourceTag
  )

  /** A full row: posting columns plus cache-only fields.
    */
  case class CachedRow(
      postingId: Long,
      values: RowValues,
      dedupeKey: String,
      publishedEpoch: Option[Long],
      detailScore: Int,
      detailBonus: Int,
      status: String,
      supersededBy: Option[Long]
  )

  // --- read-direction token matching ---

  private def attendance(token: String): Attendance = token match
    case "onsite" => Attendance.OnSite
    case "hybrid" => Attendance.Hybrid
    case "remote" => Attendance.Remote
    case other => throw UnknownToken("attendance", other)

  private def jobType(
      token: String,
      term: Option[Int],
      units: Option[String]
  ): JobType = token match
    case "fulltime" => JobType.FullTime
    case "contract" =>
      JobType.Contract(
        termDuration = term.getOrElse(
          throw MissingPayload("contract", "contract_term")),
        units = contractUnit(units.getOrElse(
          throw MissingPayload("contract", "contract_units")))
      )
    case other => throw UnknownToken("job_type", other)

  private def contractUnit(token: String): ContractTermUnit = token match
    case "days" => ContractTermUnit.Days
    case "weeks" => ContractTermUnit.Weeks
    case "months" => ContractTermUnit.Months
    case "years" => ContractTermUnit.Years
    case other => throw UnknownToken("contract_units", other)

  private def compensation(
      kind: String,
      usd: Option[Int],
      min: Option[Int],
      max: Option[Int]
  ): Compensation = kind match
    case "unlisted" => Compensation.Unlisted
    case "wage" => Compensation.Wage(usd.getOrElse(
      throw MissingPayload("wage", "comp_usd")))
    case "salary" => Compensation.Salary(usd.getOrElse(
      throw MissingPayload("salary", "comp_usd")))
    case "bounded" => Compensation.SalaryBounded(
      min.getOrElse(throw MissingPayload("bounded", "comp_min_usd")),
      max.getOrElse(throw MissingPayload("bounded", "comp_max_usd"))
    )
    case other => throw UnknownToken("comp_kind", other)

  private def jurisdiction(token: String, name: Option[String]): Jurisdiction =
    def named: String = name.getOrElse(
      throw MissingPayload(token, "jur_name"))
    token match
      case "not_applicable" => Jurisdiction.NotApplicable
      case "state" => Jurisdiction.State(named)
      case "territory" => Jurisdiction.Territory(named)
      case "province" => Jurisdiction.Province(named)
      case "country" => Jurisdiction.Country(named)
      case other => throw UnknownToken("jur_kind", other)

  private def country(token: String): Country = token match
    case "us" => Country.US
    case "uk" => Country.UK
    case "ca" => Country.CA
    case other => throw UnknownToken("country", other)

  private def location(
      kind: String,
      url: Option[String],
      city: Option[String],
      jurKind: Option[String],
      jurName: Option[String],
      countryToken: Option[String]
  ): Location = kind match
    case "online" => Online(url.getOrElse(
      throw MissingPayload("online", "location_url")))
    case "place" =>
      Place(
        city = city.getOrElse(throw MissingPayload("place", "city")),
        federalJurisdiction =
          if jurKind.isEmpty then throw MissingPayload("place", "jur_kind")
          else jurisdiction(jurKind.get, jurName),
        country = country(countryToken.getOrElse(
          throw MissingPayload("place", "country")))
      )
    case other => throw UnknownToken("location_kind", other)

  /** The populated-field count over mergeable columns, plus one bonus each
    * for compensation, location, employment type, and publish date. Per
    * DEDUPLICATION.md section 6 (CACHE_SCHEMA.md 4.4), `company_*` and the always-defined text columns
    * (`title`, `description`, `job_post_url`) are excluded: they are NOT
    * NULL on every row and counting them would inflate every score equally.
    *
    * @param posting
    *   The posting to score
    * @return
    *   The row's `detail_score`
    */
  def detailScore(posting: JobPosting): Int =
    (if posting.attendance != null then 1 else 0) +
      (if posting.compensation != null then 1 else 0) +
      (if posting.jobType != null then 1 else 0) +
      (if posting.location != null then 1 else 0) +
      (if posting.publishDate.isDefined then 1 else 0)

  /** `description.length / 1000`, floored — the tie-break of DEDUPLICATION.md section 6 (CACHE_SCHEMA.md 4.4).
    * Rewards a longer description without letting a 5000-character scrape
    * artifact out-rank a genuinely fuller row.
    *
    * @param posting
    *   The posting to score
    * @return
    *   The row's `detail_bonus`
    */
  def detailBonus(posting: JobPosting): Int =
    posting.description.length / 1000

/** A row's column holds a value of the wrong type for the codec's mapping.
  * The query selected a column the parser did not expect, or the schema
  * changed under the codec; surfacing it beats coercing.
  *
  * @param index
  *   The 0-based column position in the selected list
  * @param value
  *   The value found at that position
  */
case class ColumnTypeMismatch(index: Int, value: Any) extends Exception:
  override def getMessage: String =
    s"Column at index $index holds ${if value == null then "null" else value.getClass.getName},"

/** A row carries a discriminator token this codec does not recognize. The
  * schema and the codec disagree; this is a bug to surface, not data to
  * guess over.
  *
  * @param column
  *   The discriminator column
  * @param token
  *   The unrecognized token value
  */
case class UnknownToken(column: String, token: String) extends Exception:
  override def getMessage: String =
    s"Unknown token '$token' for column '$column'."

/** A row's discriminator demands a payload column that is null. The row
  * violates the schema's CHECK invariants, so it should never exist;
  * surfacing it beats defaulting.
  *
  * @param token
  *   The discriminator token whose variant was matched
  * @param column
  *   The payload column that was null
  */
case class MissingPayload(token: String, column: String) extends Exception:
  override def getMessage: String =
    s"Payload column '$column' is null for token '$token'."
