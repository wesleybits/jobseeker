package jobseeker.core.adzuna.schemas

import upickle.default.ReadWriter

/** Response schema for Adzuna's categories endpoint: GET
  * https://api.adzuna.com/v1/api/jobs/{country}/categories
  *
  * Corresponds to Adzuna::API::Response::Categories. This endpoint takes only
  * the path parameter 'country' and the standard app_id/app_key credentials;
  * there are no other query parameters.
  *
  * Error responses use the shared ApiError schema, as with every Adzuna
  * endpoint.
  */

/** The 200 response body of the categories endpoint: the full list of
  * categories available for a country.
  *
  * @param results
  *   An array of all the categories discovered, as `Category` objects.
  */
case class Categories(results: Vector[Category]) derives ReadWriter

/** An Adzuna job category. Corresponds to Adzuna::API::Response::Category.
  *
  * This is also referenced by other endpoint schemas (e.g. Job in
  * Search.scala); since everything in this package shares the same namespace,
  * it's used directly without an import.
  *
  * @param tag
  *   The string which should be passed to the search endpoint using the
  *   "category" query parameter (required)
  * @param label
  *   A text string describing the category, suitable for display (required)
  */
case class Category(tag: String, label: String) derives ReadWriter
