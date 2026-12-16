package jobseeker.core.adzuna.schemas

import upickle.default.ReadWriter

/** The error response body shared by every Adzuna endpoint. Corresponds to
  * Adzuna::API::Response::Exception.
  *
  * All seven endpoints in the API (search, categories, histogram,
  * top_companies, geodata, history, version) return this same structure for
  * their error responses:
  *   - 400: Incorrect parameters
  *   - 404: Resource could not be found
  *   - 410: Authorisation failed
  *   - 500: Internal server error
  *
  * Named ApiError (rather than Exception) to avoid confusion with Java's
  * java.lang.Exception.
  *
  * @param exception
  *   A string representing the class of exception (required)
  * @param display
  *   A human readable friendly error message for display.
  * @param doc
  *   A URL linking to the relevant documentation.
  */
case class ApiError(
    exception: String,
    display: Option[String],
    doc: Option[String]
) derives ReadWriter
