package jobseeker.core.adzuna.schemas

import upickle.default.ReadWriter

/** Response schema for Adzuna's search endpoint: GET
  * https://api.adzuna.com/v1/api/jobs/{country}/search/{page}
  *
  * The request-side query parameters are defined in jobseeker.core.adzuna's
  * Config/QueryConfig. This package models the response bodies documented in
  * docs/apis/adzuna/swagger.json (components: JobSearchResults, Job, Location,
  * Category, Company, Exception).
  *
  * Field names use Adzuna's snake_case wire names, mirroring the existing
  * QueryConfig, so a JSON codec can map fields directly.
  */

/** The 200 response body of the search endpoint: a page of job advertisements.
  * Corresponds to Adzuna::API::Response::JobSearchResults.
  *
  * @param count
  *   The total number of advertisements found matching the query. Optional:
  *   Adzuna omits it in some cases.
  * @param mean
  *   The mean salary across all the results, in the local currency of the
  *   country being searched. Optional.
  * @param results
  *   The jobs found on this page, in the order requested by sort_by/sort_dir
  */
case class JobSearchResults(
    count: Option[Int],
    mean: Option[Double],
    results: Vector[Job]
) derives ReadWriter

/** A single job advertisement returned by the search endpoint. Corresponds to
  * Adzuna::API::Response::Job.
  *
  * @param id
  *   A string uniquely identifying the advertisement (required)
  * @param title
  *   A summary of the advertisement (required)
  * @param description
  *   The details of the advertisement, truncated to 500 characters (required)
  * @param created
  *   The date the advertisement was placed, as an ISO 8601 date time string
  *   (required)
  * @param redirect_url
  *   A URL that redirects to the advertisement on the advertiser's site. Use
  *   this URL to send users to the advertiser's site to comply with Adzuna's
  *   terms and conditions.
  * @param adref
  *   A string which may be used with the 'ad' endpoint to re-retrieve this
  *   advertisement in the future. You may do this to confirm that the
  *   advertisement is still current.
  * @param latitude
  *   The latitude of the workspace in degrees.
  * @param longitude
  *   The longitude of the workspace in degrees.
  * @param location
  *   The nearest locality to the advertisement.
  * @param category
  *   The category of the advertisement.
  * @param company
  *   The company behind the advertisement.
  * @param salary_min
  *   The bottom end of the pay scale for this job, given in the local currency.
  * @param salary_max
  *   The top end of the pay scale for this job, given in the local currency.
  * @param salary_is_predicted
  *   Whether the salary was predicted by Adzuna's Jobsworth tool rather than
  *   supplied by the advertiser.
  * @param contract_time
  *   Either full-time or part-time, to indicate the hours of the job.
  * @param contract_type
  *   Either permanent or contract, to indicate whether the job is permanent or
  *   just a short-term contract.
  */
case class Job(
    id: String,
    title: String,
    description: String,
    created: String,
    redirect_url: Option[String] = None,
    adref: Option[String] = None,
    latitude: Option[Double] = None,
    longitude: Option[Double] = None,
    location: Option[Location] = None,
    category: Option[Category] = None,
    company: Option[Company] = None,
    salary_min: Option[Double] = None,
    salary_max: Option[Double] = None,
    salary_is_predicted: Option[SalaryPredicted] = None,
    contract_time: Option[ContractTime] = None,
    contract_type: Option[ContractType] = None
) derives ReadWriter

/** A location description attached to a job. Corresponds to
  * Adzuna::API::Response::Location.
  *
  * @param display_name
  *   A human readable name for the location.
  * @param area
  *   A description of the location, as an array of strings, each refining the
  *   location more than the previous (e.g. country, region, city).
  */
case class Location(
    display_name: Option[String],
    area: Option[Vector[String]]
) derives ReadWriter

/** Information about the hiring company. Corresponds to
  * Adzuna::API::Response::Company.
  *
  * Note: `count` and `average_salary` are only provided for statistics queries,
  * never on the search endpoint.
  *
  * @param display_name
  *   The name of the company, in the form provided by the advertiser.
  * @param canonical_name
  *   A normalised string of the company name.
  */
case class Company(
    display_name: Option[String],
    cannonical_name: Option[String] = None
) derives ReadWriter

/** Whether Adzuna predicted a job's salary via their Jobsworth tool. Models the
  * wire values "0"/"1" of Job.salary_is_predicted.
  *
  * @param predicted
  *   True when the salary was predicted, false when it was supplied by the
  *   advertiser
  */
enum SalaryPredicted(val predicted: Boolean):
  case No extends SalaryPredicted(false)
  case Yes extends SalaryPredicted(true)

given ReadWriter[SalaryPredicted] = upickle
  .readwriter[String]
  .bimap(
    {
      case SalaryPredicted.Yes => "1"
      case SalaryPredicted.No  => "0"
    },
    {
      case "1" => SalaryPredicted.Yes
      case "0" => SalaryPredicted.No
    }
  )

object SalaryPredicted:
  /** Parse Adzuna's wire values "0"/"1". Anything other than "1" is treated as
    * not predicted, since that's the only meaningful value per the spec.
    *
    * @param wire
    *   The raw string from the API
    * @return
    *   The parsed value
    */
  def fromWire(wire: String): SalaryPredicted =
    if wire == "1" then Yes else No

/** The hours of a job, as returned in Job.contract_time. Models Adzuna's
  * 'full_time'/'part_time' wire values.
  */
enum ContractTime:
  case FullTime, PartTime

given ReadWriter[ContractTime] = upickle
  .readwriter[String]
  .bimap(
    {
      case ContractTime.FullTime => "full_time"
      case ContractTime.PartTime => "part_time"
    },
    {
      case "full_time" => ContractTime.FullTime
      case "part_time" => ContractTime.PartTime
    }
  )

/** Permanent vs short-term contract, as returned in Job.contract_type. Models
  * Adzuna's 'permanent'/'contract' wire values.
  */
enum ContractType:
  case Permanent, Contract

given ReadWriter[ContractType] = upickle
  .readwriter[String]
  .bimap(
    {
      case ContractType.Contract  => "contract"
      case ContractType.Permanent => "permanent"
    },
    {
      case "permanent" => ContractType.Permanent
      case "contract"  => ContractType.Contract
    }
  )


