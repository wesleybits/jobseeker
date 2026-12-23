package jobseeker.source

import java.nio.charset.StandardCharsets

import scala.concurrent.{Future, ExecutionContext}
import scala.util.{Try, Success, Failure}

import upickle.default.{write}

import jobseeker.core.remotely.schemas, schemas.given, schemas.{JobListing}
import jobseeker.core.remotely.{Client, Config, WorkModel}
import jobseeker.core.*
  import java.time.Instant

  /** Source adapter for the Remotely job listings API.
  *
  * Remotely's list endpoint only supports pagination (`offset`/`limit`), so
  * this adapter fetches pages and applies the config's QueryConfig refinements
  * client-side before extracting JobPostings.
  */
class Remotely(config: Config) extends SourceAdapter[schemas.JobListingsResponse, schemas.JobListing]:
  private val client = Client(config)

  /**
    * Take a core.remotely.schemas.JobListing, render it to JSON, and extract
    * UTF-8 bytes of it.
    *
    * @param post
    *   The schemas.JobListing structure to get the bytes of
    * @return
    *   The UTF-8 array of bytes
    */
  def makeRawBytes(post: schemas.JobListing): Vector[Byte] =
    write(post)
      .getBytes(StandardCharsets.UTF_8)
      .toVector

  /**
    * Given a Config, fetch job posts. Implementation must never throw.
    *
    * Walks the list endpoint page by page (`offset`/`limit`), collecting every
    * listing each page returns. Fetching stops when `targetMatches` listings
    * have been collected, when a page comes back empty, or when the walked
    * offsets have covered `total_count`. The QueryConfig refinement pass runs
    * during extraction, so listings rejected there are dropped there instead.
    *
    * The first page is returned as the API sent it, so a single-page fetch is
    * a pass-through of what Remotely returned. Multi-page fetches are re-wrapped
    * into one page, with `updated_at` taken from the last walked page.
    *
    * The walked page is wrapped in a `Raws` carrying the config's tag, so the
    * batch is traceable to the configuration that produced it.
    *
    * @param config
    *   A config object that determines what we're searching for, and how to
    *   get it.
    * @return
    *   An async fetching of the requested job posts, wrapped in a Raws.
    */
  def fetch()(using ExecutionContext): Future[Raws[schemas.JobListingsResponse]] =
    val pageSize = config.query.targetMatches max 1 min 100

    def walk(
        offset: Int,
        kept: Vector[schemas.JobListing],
        last: Option[schemas.JobListingsResponse]
    ): Future[schemas.JobListingsResponse] =
      client.jobListings(offset, pageSize).flatMap: page =>
        page match
          case Left(apiErr) =>
            System.err.println(s"Remotely error: ${write(apiErr, indent = 2)}")
            last match
              case Some(walked) => Future.successful(pageWith(walked, kept))
              case None => Future.successful(emptyResponse(offset, pageSize))
          case Right(page) =>
            val collected = kept ++ page.jobs

            if collected.length >= config.query.targetMatches ||
              page.jobs.isEmpty || offset + pageSize >= page.total_count then
              // single page: pass the API's response through untouched
              if last.isEmpty then Future.successful(page)
              else Future.successful(pageWith(page, collected))
            else
              // flatMap chains each walked page without blocking the caller
              walk(offset + pageSize, collected, Some(page))

    // the page-walking machinery works in bare responses; wrap the final
    // result once, here, so the tag rides on the pipeline-facing type
    walk(0, Vector.empty, None).map(page => Raws(tag = config.tag, payload = page))

  /**
    * Extract data from `content` to fill a JobPosting, collecting any
    * extraction problems as ExtractFailures in the returned Extracted.
    *
    * Applies the config's QueryConfig refinement pass to the listings before
    * extraction, drops the listings the refinement rejects, and fetches each
    * kept listing's detail endpoint for its full HTML description. A detail
    * response that offers no description is extracted as-is, without one;
    * listings whose detail fetch fails entirely fall back to whatever
    * description the page copy carried, which may also be none.
    *
    * When a listing already carries its full description (the detail endpoint
    * only differs in guaranteeing it), the detail fetch is skipped entirely.
    *
    * @param config
    *   A config object that determines what we're searching for, and how to
    *   get it.
    * @param content
    *   The Raws to extract from; its payload carries the listings
    * @return
    *   The successfully extracted JobPostings, with what failed
    *   extraction
    */
  def extract(content: Raws[schemas.JobListingsResponse]): Extraction =
    // extract has no ExecutionContext parameter per the SourceAdapter
    // contract, so detail fetches run on the global pool
    given ExecutionContext = ExecutionContext.global

    val kept = content.payload.jobs.filter(passesRefinement)

    val acc = Vector.newBuilder[JobPosting]
    val failed = Vector.newBuilder[ExtractFailure]

    def collect(
        listing: schemas.JobListing,
        stableId: Vector[Byte],
        description: String
    ): Unit =
      Try(buildPosting(listing, description, stableId)) match
        case Success(posting) => acc += posting
        case Failure(exn) =>
          failed += ExtractFailure(
            stableId = stableId,
            reason = Option(exn.getMessage)
              .getOrElse(s"${exn.getClass.getSimpleName}"),
            stackTrace = exn.getStackTrace)

    // walk the kept listings one at a time, chaining detail fetches without
    // blocking the calling thread
    def loop(rest: Vector[schemas.JobListing]): Extraction =
      if rest.isEmpty then Future.successful(Extracted(acc.result(), failed.result()))
      else
        val listing = rest.head
        val others = rest.tail
        val stableId = makeStableId(listing)
        listing.description match
          case Some(full) =>
            // the listing already carries its description; no detail fetch
            // needed
            collect(listing, stableId, full)
            loop(others)
          case None =>
            client.jobListing(listing.slug).flatMap: detail =>
              detail match
                case Left(apiErr) =>
                  // detail fetch failed; fall back to the page copy
                  System.err.println(s"Remotely error: ${write(apiErr, indent = 2)}")
                  collect(listing, stableId, "")
                  loop(others)
                case Right(fetched) =>
                  collect(listing, stableId, fetched.job.description.getOrElse(""))
                  loop(others)

    loop(kept)

  /** Map a listing's publication timestamp onto the core publishDate.
    * Remotely's pubDate is an optional Unix seconds timestamp; postings
    * without one carry None, since the cache's fuzzy dedupe window has no
    * date to compare in that case.
    */
  private def extractPublishDate(listing: schemas.JobListing): Option[Instant] =
    listing.pubDate.map(Instant.ofEpochSecond)

  /** Build a JobPosting from a schemas.JobListing and its (detail-fetched)
    * HTML description. Called only from within a Try so extract can never
    * throw.
    */
  private def buildPosting(
      listing: schemas.JobListing,
      description: String,
      stableId: Vector[Byte]
  ): JobPosting =
    JobPosting(
      attendance = extractAttendance(listing),
      compensation = extractCompensation(listing),
      description = description,
      hiringCompany = extractCompany(listing),
      jobType = extractJobType(listing),
      location = extractLocation(listing),
      rawText = write(listing, indent = 2),
      source = SourceTag.Remotely(config.tag),
      stableId = stableId,
      title = listing.title,
      jobPostUrl = listing.applicationLink,
      publishDate = extractPublishDate(listing)
    )

  /** Map a listing's workModel onto the core Attendance model. Remote and
    * Hybrid map directly; anything else, including listings that don't
    * advertise a work model, falls back to OnSite.
    */
  private def extractAttendance(listing: schemas.JobListing): Attendance =
    listing.workModel match
      case Some(model) if model.trim.equalsIgnoreCase("Remote") => Attendance.Remote
      case Some(model) if model.trim.equalsIgnoreCase("Hybrid") => Attendance.Hybrid
      case _                                                      => Attendance.OnSite

  /** Map a listing's advertised salary range onto the core Compensation
    * model. Listings without an advertised range are Unlisted.
    */
  private def extractCompensation(listing: schemas.JobListing): Compensation =
    (listing.minSalary, listing.maxSalary) match
      case (Some(min), Some(max)) if max > min =>
        Compensation.SalaryBounded(min.round.toInt, max.round.toInt)
      case (Some(min), _) => Compensation.Salary(min.round.toInt)
      case _              => Compensation.Unlisted

  /** Map a listing's jobType onto the core JobType model. Remotely doesn't
    * expose contract term lengths, so contracts are recorded as indefinite
    * with a default unit.
    */
  private def extractJobType(listing: schemas.JobListing): JobType =
    listing.jobType match
      case Some(kind) if kind.trim.equalsIgnoreCase("Contract") =>
        JobType.Contract(1, ContractTermUnit.Years)
      case _ => JobType.FullTime

  /** Build a core Company from a listing. Business and website aren't
    * available from the listings API, so they're left as placeholders.
    */
  private def extractCompany(listing: schemas.JobListing): Company =
    Company(
      name = listing.companyName,
      business = "Unlisted",
      website = "",
      country = Country.US)

  /** Map a listing's locations onto the core Location model. Falls back to
    * Online when no location info is available; a listing's country-level
    * locations become the Place's country with no jurisdiction detail.
    */
  private def extractLocation(listing: schemas.JobListing): Location =
    listing.locations match
      case Some(locs) if locs.nonEmpty =>
        val first = locs.head.trim
        Place(
          city = "",
          federalJurisdiction = Jurisdiction.NotApplicable,
          country = countryFromName(first))
      case _ =>
        Online(listing.companyLogo.getOrElse(""))

  /** Map a Remotely location name onto a core Country. Remotely lists
    * country-level locations; anything outside the supported set is treated
    * as US.
    */
  private def countryFromName(name: String): Country =
    name.trim.toLowerCase match
      case "united kingdom" | "uk" | "great britain" | "england" |
           "scotland" | "wales" =>
        Country.UK
      case "canada" => Country.CA
      case _        => Country.US

  /** Apply the config's QueryConfig refinement pass to a listing. An empty
    * refinement vector means any value is acceptable for that dimension.
    */
  private def passesRefinement(listing: schemas.JobListing): Boolean =
    val q = config.query

    // at least one keyword must appear in the title, tags, or description
    val keywordOk =
      q.keywords.isEmpty || {
        val haystack = (listing.title +: listing.tags.getOrElse(Vector.empty))
          ++ listing.description.toVector
        val text = haystack.mkString(" ").toLowerCase
        q.keywords.exists(keyword => text.contains(keyword.trim.toLowerCase))
      }

    val categoryOk =
      q.categories.isEmpty || listing.mainCategory.exists(category =>
        q.categories.contains(category))

    val workModelOk =
      q.workModels.isEmpty || listing.workModel.exists(model =>
        q.workModels.contains(workModelFromWire(model)))

    val jobTypeOk =
      q.jobTypes.isEmpty || listing.jobType.exists(jobType =>
        q.jobTypes.contains(jobType))

    val seniorityOk =
      q.seniorities.isEmpty || listing.seniorityLevel.exists(seniority =>
        q.seniorities.contains(seniority))

    val salaryOk =
      if q.requireAdvertisedSalary then listing.minSalary.isDefined
      else if q.minSalary.isDefined || q.maxSalary.isDefined then
        // range bounds only apply when a salary is advertised
        listing.minSalary.isDefined &&
        q.minSalary.forall(min => listing.minSalary.exists(_ >= min)) &&
        q.maxSalary.forall(max => listing.maxSalary.exists(_ >= max))
      else true

    val currencyOk =
      q.currencies.isEmpty || listing.currency.exists(currency =>
        q.currencies.contains(currency))

    val locationOk =
      q.locations.isEmpty || listing.locations.exists(locs =>
        locs.exists(location => q.locations.contains(location)))

    val companyOk =
      q.companies.isEmpty || q.companies.contains(listing.companyName)

    val expiryOk =
      if q.excludeExpired then
        listing.expiryDate.forall(_ > System.currentTimeMillis() / 1000)
      else true

    keywordOk && categoryOk && workModelOk && jobTypeOk && seniorityOk &&
    salaryOk && currencyOk && locationOk && companyOk && expiryOk

  /** Map a listing's wire workModel string onto the core WorkModel model. */
  private def workModelFromWire(wire: String): WorkModel =
    wire.trim.toLowerCase match
      case "hybrid"   => WorkModel.Hybrid
      case "on site" | "onsite" | "on-site" => WorkModel.OnSite
      case _          => WorkModel.Remote

  /** An empty listing page, used when the list endpoint errored before any
    * page could be walked.
    */
  private def emptyResponse(offset: Int, limit: Int): schemas.JobListingsResponse =
    schemas.JobListingsResponse(
      usage = "Link back to the listing URL and mention Remotely as a source.",
      updated_at = 0,
      offset = offset,
      limit = limit,
      total_count = 0,
      jobs = Vector.empty)

  /** Re-wrap collected listings as a list page, carrying the last walked
    * page's metadata so the response still describes where it came from.
    */
  private def pageWith(
      walked: schemas.JobListingsResponse,
      jobs: Vector[schemas.JobListing]
  ): schemas.JobListingsResponse =
    walked.copy(
      total_count = jobs.length,
      jobs = jobs)
