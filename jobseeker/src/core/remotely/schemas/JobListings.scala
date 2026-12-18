package jobseeker.core.remotely.schemas

import upickle.default.ReadWriter

/** Response schema for the Remotely job-listings endpoints:
  *   - GET https://tryremotely.com/api/v1/job-listings
  *   - GET https://tryremotely.com/api/v1/job-listings/{slug}
  *
  * The request-side query parameters are defined in jobseeker.core.remotely's
  * Config/QueryConfig. This package models the response bodies documented in
  * docs/apis/remotely/openapi.json (components: JobListingsResponse,
  * JobListingResponse, JobListing, Error).
  *
  * Remotely's wire names are mixed-case camelCase (companyName, mainCategory,
  * applicationLink, etc.), so the fields here mirror those wire names exactly,
  * letting a JSON codec map fields directly.
  */

/** The 200 response body of GET /api/v1/job-listings (and its legacy path
  * GET /api/v1): one page of published job listings.
  * Corresponds to the JobListingsResponse schema.
  *
  * @param usage
  *   The attribution terms that apply to this data (required). Naming Remotely
  *   as the source and linking back to the listing URL is a condition of use.
  * @param updated_at
  *   Unix timestamp of when this response was generated (required).
  * @param offset
  *   The offset that produced this page (required).
  * @param limit
  *   The limit that produced this page (required).
  * @param total_count
  *   Total records available across all pages (required). Use it to decide
  *   whether to request the next page.
  * @param jobs
  *   The listings on this page, newest first (required).
  */
case class JobListingsResponse(
    usage: String,
    updated_at: Long,
    offset: Int,
    limit: Int,
    total_count: Int,
    jobs: Vector[JobListing]
) derives ReadWriter

/** The 200 response body of GET /api/v1/job-listings/{slug}: a single job
  * listing, including its full HTML description and application link.
  * Corresponds to the JobListingResponse schema.
  *
  * @param usage
  *   The attribution terms that apply to this data (required).
  * @param updated_at
  *   Unix timestamp of when this response was generated (required).
  * @param job
  *   The job listing (required).
  */
case class JobListingResponse(
    usage: String,
    updated_at: Long,
    job: JobListing
) derives ReadWriter

/** A published job listing. Corresponds to the JobListing schema.
  *
  * The same shape appears both as an item in JobListingsResponse.jobs and as
  * the body of JobListingResponse.job. Fields marked required are always
  * present; the optional ones may be omitted from the wire JSON, and the
  * nullable ones may be explicitly null.
  *
  * @param slug
  *   Stable identifier, and the path segment of the listing URL, used to fetch
  *   this listing from GET /api/v1/job-listings/{slug} (required)
  * @param title
  *   Job title as advertised (required)
  * @param mainCategory
  *   Category, e.g. Engineering, Sales, Design (optional)
  * @param companyName
  *   Name of the hiring company (required)
  * @param companyLogo
  *   Absolute URL of the company logo, or an empty string (optional)
  * @param jobType
  *   Employment type, e.g. Full time, Contract (optional)
  * @param workModel
  *   Remote, Hybrid or On site (optional)
  * @param seniorityLevel
  *   Seniority, e.g. Junior, Mid level, Senior (optional)
  * @param minSalary
  *   Bottom of the advertised salary range, null when not advertised
  * @param maxSalary
  *   Top of the advertised salary range, null when not advertised
  * @param currency
  *   ISO currency code for the salary range, e.g. USD or GBP
  * @param locations
  *   Countries or regions candidates must be located in
  * @param tags
  *   Skills and technologies attached to the listing
  * @param description
  *   Full job description as HTML. Only guaranteed present on the detail
  *   endpoint's response; treat as optional when decoding a page item.
  * @param pubDate
  *   Unix timestamp of publication
  * @param expiryDate
  *   Unix timestamp of expiry
  * @param applicationLink
  *   Canonical listing URL to send applicants to (required). Attribution is a
  *   condition of use: link back to this URL when surfacing the listing.
  * @param guid
  *   Globally unique identifier; same value as applicationLink
  */
case class JobListing(
    slug: String,
    title: String,
    mainCategory: Option[String] = None,
    companyName: String,
    companyLogo: Option[String] = None,
    jobType: Option[String] = None,
    workModel: Option[String] = None,
    seniorityLevel: Option[String] = None,
    minSalary: Option[Double] = None,
    maxSalary: Option[Double] = None,
    currency: Option[String] = None,
    locations: Option[Vector[String]] = None,
    tags: Option[Vector[String]] = None,
    description: Option[String] = None,
    pubDate: Option[Long] = None,
    expiryDate: Option[Long] = None,
    applicationLink: String,
    guid: Option[String] = None
) derives ReadWriter