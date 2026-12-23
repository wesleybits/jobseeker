package jobseeker.source

import java.nio.charset.StandardCharsets

import scala.concurrent.{Future, ExecutionContext}
import scala.util.{Try, Success, Failure}

import upickle.default.{write}

import jobseeker.core.adzuna.schemas, schemas.given, schemas.{JobSearchResults}
import jobseeker.core.adzuna.{Client, Config}
import jobseeker.core.*
  import java.time.Instant

class Adzuna(config: Config) extends SourceAdapter[schemas.JobSearchResults, schemas.Job]:
  private val client = Client(config)
  /**
    * Take a core.adzuna.schemas.Job, render it to JSON, and extract UTF-8 bytes of it.
    *
    * @param post
    *  The schemas.Job structure to get the bytes of
    * @return
    *   The UTF-8 array of bytes 
    */
  def makeRawBytes(post: schemas.Job): Vector[Byte] =
    write(post)
      .getBytes(StandardCharsets.UTF_8)
      .toVector

  /**
    * Given a Config, fetch job posts. Implementation must never throw.
    *
    * The fetched results are wrapped in a `Raws` carrying the config's tag,
    * so the batch is traceable to the configuration that produced it.
    *
    * @param config
    *   A config object that determines what we're searching for, and how to get it.
    * @return
    *   An async fetching of the requested job posts, wrapped in a Raws.
    */
  def fetch()(using ExecutionContext): Future[Raws[schemas.JobSearchResults]] =
    val empty = JobSearchResults(Some(0), Some(0.0), Vector.empty)
    client.search(1).map:
      case Left(apiErr) =>
        val error = write(apiErr, indent = 2)
        System.err.println(s"Adzuna error: ${error}")
        Raws(tag = config.tag, payload = empty)
      case Right(results) =>
        Raws(tag = config.tag, payload = results)

  /**
    * Extract data from `content` to fill a JobPosting, collecting any
    * extraction problems as ExtractFailures in the returned Extracted.
    *
    * @param content
    *   The Raws to extract from; its tag stamps source attribution on the
    *   postings
    * @return
    *   The successfully extracted JobPostings, with what failed extraction
    */
  def extract(content: Raws[schemas.JobSearchResults]): Extraction =
    // extract is called after fetch, so country defaults still come from the
    // config; source tagging rides on the Raws' tag instead.
    val results: Vector[Try[JobPosting | ExtractFailure]] =
    content.payload.results.map: post =>
      val stableId = makeStableId(post)
      Try(buildPosting(post, stableId, config))
        .recover[JobPosting | ExtractFailure]:
          case exn: Throwable =>
            ExtractFailure(
              stableId = stableId,
              reason = Option(exn.getMessage)
                .getOrElse(s"${exn.getClass.getSimpleName}"),
              stackTrace = exn.getStackTrace)

    val postings = results.collect { case Success(posting: JobPosting) => posting }
    val failures = results.collect { case Success(failure: ExtractFailure) => failure }
    Future.successful(Extracted(postings, failures))

  /** Build a JobPosting from a schemas.Job. Called only from within a Try so
    * extract can never throw.
    */
  private def buildPosting(post: schemas.Job, stableId: Vector[Byte], config: Config): JobPosting =
    JobPosting(
      attendance = extractAttendance(post),
      compensation = extractCompensation(post),
      description = post.description,
      hiringCompany = extractCompany(post, config),
      jobType = extractJobType(post),
      location = extractLocation(post, config),
      rawText = write(post, indent = 2),
      source = SourceTag.Adzuna(config.tag),
      stableId = stableId,
      title = post.title,
      jobPostUrl = post.redirect_url.getOrElse(""),
      publishDate = extractPublishDate(post))

  /** Map Adzuna's created timestamp onto the core publishDate. Adzuna
    * documents created as a required ISO 8601 date-time string, so it is
    * parsed into an Instant; a blank value is treated as absent.
    */
  private def extractPublishDate(post: schemas.Job): Option[Instant] =
    Option(post.created.trim)
      .filter(_.nonEmpty)
      .flatMap(s => Try(Instant.parse(s)).toOption)


  /** Map the Adzuna contract fields onto the core Attendance model. Adzuna
    * doesn't expose remote/hybrid status, so OnSite is the default.
    */
  private def extractAttendance(post: schemas.Job): Attendance =
    post.contract_time match
      case Some(schemas.ContractTime.PartTime) => Attendance.OnSite
      case _                                   => Attendance.OnSite

  /** Map the Adzuna contract fields onto the core JobType model. Adzuna
    * doesn't expose contract term lengths, so contracts are recorded as
    * indefinite with a default unit.
    */
  private def extractJobType(post: schemas.Job): JobType =
    post.contract_type match
      case Some(schemas.ContractType.Contract) =>
        JobType.Contract(1, ContractTermUnit.Years)
      case _ => JobType.FullTime

  /** Map the Adzuna salary fields onto the core Compensation model. Salaries
    * are reported in the searched country's local currency; the core model
    * assumes USD, so conversion would need to happen upstream.
    */
  private def extractCompensation(post: schemas.Job): Compensation =
    (post.salary_min, post.salary_max) match
      case (Some(min), Some(max)) if max > min =>
        Compensation.SalaryBounded(min.round.toInt, max.round.toInt)
      case (Some(min), _) => Compensation.Salary(min.round.toInt)
      case _              => Compensation.Unlisted

  /** Build a core Company from the Adzuna Company structure. Business and
    * website aren't available from Adzuna, so they're left as placeholders.
    */
  private def extractCompany(post: schemas.Job, config: Config): Company =
    val name = post.company
      .flatMap(c => c.display_name.orElse(c.cannonical_name))
      .getOrElse("Unknown")
    Company(
      name = name,
      business = "Unlisted",
      website = "",
      country = extractCountry(post, config))

  /** Map an Adzuna location onto the core Location model. Falls back to
    * Online when no locality info is available. Jurisdictions are derived from
    * the area list, which narrows from country to region to city; when the
    * list doesn't contain a region before the city, jurisdiction is recorded
    * as NotApplicable.
    */
  private def extractLocation(post: schemas.Job, config: Config): Location =
    post.location match
      case Some(loc) =>
        val areas = loc.area.getOrElse(Vector.empty)
        val city = loc.display_name
          .orElse(areas.lastOption)
          .getOrElse("")
        val jurisdiction =
          if areas.length >= 2 then Jurisdiction.State(areas(areas.length - 2))
          else Jurisdiction.NotApplicable
        Place(
          city = city,
          federalJurisdiction = jurisdiction,
          country = countryFromCode(config.country))
      case None =>
        Online("")

  private def extractJurisdiction(country: Country, areas: Vector[String]): Jurisdiction =
    val jurisindex = areas.length - 2
    country match
      case Country.UK if areas.length >= 2 => Jurisdiction.Country(areas(jurisindex))
      case Country.CA if areas.length >= 2 => Jurisdiction.Province(areas(jurisindex))
      case Country.US if areas.length >= 2 => usStateOrTerritory(areas(jurisindex))
      case _          if areas.length >= 2 => Jurisdiction.Territory(areas(jurisindex))
      case _                               => Jurisdiction.NotApplicable

  private def usStateOrTerritory(abbreviation: String): Jurisdiction =
    // since this doesn't change all that often, there's no harm in hard-coding it.
    abbreviation match
      case "AS" | "GU" | "MP" | "PR" | "VI" => Jurisdiction.Territory(abbreviation)
      case _                                => Jurisdiction.State(abbreviation)

  /** Map the config's ISO 3166-1 alpha-2 country code onto a core Country. */
  private def extractCountry(post: schemas.Job, config: Config): Country =
    countryFromCode(config.country)

  private def countryFromCode(code: String): Country =
    // Great Britain is the big island, and part of the UK. Shouldn't be
    // used interchangibly, but sometimes it is.
    code.trim.toUpperCase match
      case "GB" | "UK" => Country.UK
      case "CA"        => Country.CA
      case _           => Country.US

