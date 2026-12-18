package jobseeker.core.adzuna

import jobseeker.core.SourceAdapterConfig
import jobseeker.core.WorkProfile

/** Baseline Adzuna search configuration. To get your own Adzuna app ID and key,
  * visit developer.adzuna.com and sign up. Your free credentials are good for
  * 25 calls per month. If you need more than that, you'll need to pay for a
  * subscription.
  *
  * @param appKey
  *   Secret app key to authenticate with the Adzuna API
  * @param appId
  *   Secret app ID to authenticate with the Adzuna API
  * @param country
  *   The ISO-standard 2-letter contry code to use when searching the API. This
  *   constrains search results to only the country referenced.
  * @param query
  *   Query to run against their job search API
  */
case class Config(
    tag: String,
    appKey: String,
    appId: String,
    country: String,
    query: QueryConfig = QueryConfig(),
    rootUrl: String = "https://api.adzuna.com/v1/api"
) extends SourceAdapterConfig[QueryConfig]

/** Adzuna query structure. These are added to the query parameters of their
  * search API endpoint. The weird snake-casing is indicative of how they appear
  * in the URL.
  *
  * @param category
  *   The category tag, as returned by the "category" endpoint.
  * @param what
  *   The keywords to search for. Multiple terms may be space separated.
  * @param what_and
  *   The keywords to search for, all keywords must be found. Space delimited
  * @param what_phrase
  *   An entire phrase which must be found in the description or title.
  * @param what_or
  *   The keywords to search for, any keywords may be found. Multiple terms may
  *   be space separated.
  * @param what_exclude
  *   Keywords to exclude from the search. Multiple terms may be space
  *   separated.
  * @param title_only
  *   Keywords to find, but only in the title. Multiple terms may be space
  *   separated.
  * @param where
  *   The geographic centre of the search. Place names, postal codes, etc. may
  *   be used.
  * @param distance
  *   The distance in kilometres from the centre of the place described by the
  *   'where' parameter. Defaults to 5km.
  * @param location
  *   The location names in order of narrowing specificity. For example, if
  *   you're searching for work in the UK, and you specify
  *   `["UK", "South East England", "Surrey"]`, then Adzuna will perform a
  *   search over the county of Surrey. Similarly, for the US, if you specify
  *   ["US", "Massachusetts", "Sussex", "Boston"], you will search for roles
  *   only in Boston, MA. Up to 8 elements are supported. Later places are
  *   required to exist within the boundries of all prior named places.
  * @param max_days_old
  *   The age of the oldest advertisment in days that will be returned.
  * @param sort_dir
  *   The direction to order the search results.
  * @param sort_by
  *   The ordering of the search results. This is a schema field.
  * @param salary_min
  *   The minimum salary we wish to get results for.
  * @param salary_max
  *   The maximum salary we wish to get results for.
  * @param toggles
  *   Replaces the janky binary flags of `salary_include_unknown`, `full_time`,
  *   `part_time`, `contract`, and `permanent`. Inclusion of these strings in
  *   this field will constrain the search results in the following ways:
  *   - `salary_include_unknown` will allow jobs posts that don't include salary
  *     expectations
  *   - `full_time` will restrict results to only include full-time jobs
  *   - `part_time` will restrict results to only include part-time jobs
  *   - `contract` will restrict results to only include temporary contracted
  *     roles
  *   - `permanent` will restrict results to only include perament roles
  * @param company
  *   The canonical company name. This may be returned in a
  *   Adzuna::API::Response::Company object when a job is returned.
  */
case class QueryConfig(
    category: Option[String] = None,
    what: Option[String] = None,
    what_and: Option[String] = None,
    what_phrase: Option[String] = None,
    what_or: Option[String] = None,
    what_exclude: Option[String] = None,
    title_only: Option[String] = None,
    where: Option[String] = None,
    distance: Option[Int] = None,
    location: Vector[String] = Vector.empty,
    max_days_old: Option[Int] = None,
    sort_dir: Option[SortDir] = None,
    sort_by: Option[String] = None,
    salary_min: Option[Int] = None,
    salary_max: Option[Int] = None,
    toggles: Vector[SearchOption] = Vector.empty,
    company: Option[String] = None
)

/** For the `sort_dir` option. Sorting goes "up" or "down".
  *
  * @param value
  *   Either `"up"` or `"down"` literals. Anything else is invalid.
  */
enum SortDir(val value: "up" | "down"):
  case Up extends SortDir("up")
  case Down extends SortDir("down")

enum SearchOption(val queryField: String):
  case SalaryIncludeUnknown extends SearchOption("salary_include_unknown")
  case FullTime extends SearchOption("full_time")
  case PartTime extends SearchOption("part_time")
  case Contract extends SearchOption("contract")
  case Permanent extends SearchOption("permanent")
