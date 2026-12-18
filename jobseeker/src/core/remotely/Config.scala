package jobseeker.core.remotely

import jobseeker.core.{SourceAdapterConfig}

/** Remotely configuration object. This contains everything we'll
  *  need to consume job posts from the Remotely API
  *
  * @param tag
  *   The name of this source. Useful for tracking a JobPosting to it's source configuration.
  * @param query
  *   Search paramters to use to refine this source's results.
  * @param rootUrl
  *   The root URL and path prefix for the Remotely API. Default value is THE remotely API.
  */
case class Config(
  tag: String,
  query: QueryConfig = QueryConfig(),
  rootUrl: String = ""
) extends SourceAdapterConfig[QueryConfig]

/** Remotely query configuration. This drives the refinement pass over the
  * listings returned from the Remotely API, filtering out irrelevant jobs.
  *
  * The Remotely job-listings endpoint only supports pagination (`offset` and
  * `limit`), so every filter below is applied client-side to the fetched pages
  * before they're matched against a worker profile.
  *
  * @param targetMatches
  *   The nubmer of matches we want to produce, post refinements.
  * @param keywords
  *   Keywords to look for in a listing's title, tags and description. When
  *   present, at least one keyword must be found for a listing to be kept.
  * @param categories
  *   The main categories a listing must belong to, e.g. Engineering, Sales,
  *   Design. Empty means any category is acceptable.
  * @param workModels
  *   The work models a listing may offer, e.g. Remote, Hybrid or On site.
  *   Empty means any work model is acceptable.
  * @param jobTypes
  *   The employment types a listing may offer, e.g. Full time or Contract.
  *   Empty means any employment type is acceptable.
  * @param seniorities
  *   The seniority levels a listing may target, e.g. Junior, Mid level or
  *   Senior. Empty means any seniority is acceptable.
  * @param minSalary
  *   The bottom of a listing's advertised salary range. Listings without an
  *   advertised salary are kept only when `requireAdvertisedSalary` is false.
  * @param maxSalary
  *   The top of a listing's advertised salary range. Same null-salary handling
  *   as `minSalary`.
  * @param currencies
  *   ISO currency codes a listing's salary range may use, e.g. USD, GBP.
  *   Empty means any currency is acceptable.
  * @param locations
  *   Locations a listing requires candidates to be in. When present, a
  *   listing must include at least one of these locations to be kept.
  * @param companies
  *   Company names a listing must belong to. Empty means any company is
  *   acceptable.
  * @param excludeExpired
  *   When true, listings whose expiry timestamp has passed are dropped. When
  *   false, expiry is ignored.
  * @param requireAdvertisedSalary
  *   When true, listings without an advertised salary range are dropped.
  *   When false, they are kept.
  */
case class QueryConfig(
  targetMatches: Int = 100,
  keywords: Vector[String] = Vector.empty,
  categories: Vector[String] = Vector.empty,
  workModels: Vector[WorkModel] = Vector.empty,
  jobTypes: Vector[String] = Vector.empty,
  seniorities: Vector[String] = Vector.empty,
  minSalary: Option[Double] = None,
  maxSalary: Option[Double] = None,
  currencies: Vector[String] = Vector.empty,
  locations: Vector[String] = Vector.empty,
  companies: Vector[String] = Vector.empty,
  excludeExpired: Boolean = false,
  requireAdvertisedSalary: Boolean = false
)

/** The work model a listing may offer. Models the `workModel` field of a
  * Remotely job listing.
  */
enum WorkModel:
  case Remote extends WorkModel
  case Hybrid extends WorkModel
  case OnSite extends WorkModel
