package jobseeker.core.adzuna

import scala.concurrent.{Future, ExecutionContext}
import scala.util.{Failure, Success, Try}
import schemas.*, schemas.given

import requests.*
import upickle.default.*

/** An abstraction over the Adzuna job search API. Since we're only using this
  * to look up job posts, we'll only need to interface with `search` and
  * `categories` endpoints.
  *
  * @param config
  *   The connection and search configuration. See `./Config.scala` for the
  *   schema and details.
  */
final class Client(config: Config):
  import Client.given

  /** Search for jobs. Query parameters for this search are specified in the
    * config.
    *
    * @param page
    *   The 1-based page of results to fetch. Adzuna paginates, so callers that
    *   want the full result set have to walk the pages themselves.
    * @return
    *   Returns Either the error sent back by Adzuna, or a set of job search
    *   results. In the future.
    */
  def search(
      page: Int = 1
  )(using
      ExecutionContext
  ): Client.Result[JobSearchResults] =
    val url = s"${config.rootUrl}/jobs/${config.country}/search/$page"
    val params = Client.credentials(config) ++ Client.searchQueryParams(config)

    Client
      .send(url, params)
      .map(Client.decode(Client.readJobSearchResults))

  /** List categories appropriate to the configured country.
    *
    * @return
    *   Eitehr the error sent back by Adzuna, or a listing of valid categories.
    */
  def categories()(using ExecutionContext): Client.Result[Categories] =
    val url = s"${config.rootUrl}/jobs/${config.country}/categories"
    val params = Client.credentials(config)

    Client
      .send(url, params)
      .map(Client.decode(Client.readCatagories))

object Client:
  type Result[T] = Future[Either[ApiError, T]]

  /** The app_id/app_key pair that every Adzuna endpoint requires, even the ones
    * with no other query parameters.
    *
    * @param config
    *   The config holding the credentials
    * @return
    *   The authentication parameters to append to a request
    */
  private def credentials(config: Config): Seq[(String, String)] =
    Seq("app_id" -> config.appId, "app_key" -> config.appKey)

  /** Build the query string of the search endpoint from the config's query.
    *
    * Adzuna spells several of these parameters with underscores, so the odd
    * snake-casing of `QueryConfig` mirrors the wire format directly. Unset
    * options are dropped rather than sent as empty values, so that Adzuna's own
    * defaults apply.
    *
    * @param config
    *   The adapter configuration to build the query parameters from
    * @return
    *   The ordered request parameters for the search endpoint
    */
  private def searchQueryParams(config: Config): Seq[(String, String)] =
    val query = config.query

    // `location0`...`location7` are positional, so they're emitted in order and
    // skipped entirely once the caller runs out of places to name.
    val locations = query.fold(Vector.empty[String])(_.location)
    val locationParams = locations.zipWithIndex
      .map((place, index) => s"location$index" -> place)
    // These are a single set of options in the config, but the wire format
    // expects them as one flag each, set to the literal "1".
    val toggles = query.fold(Vector.empty[SearchOption])(_.toggles)
    val toggleParams = toggles.map(option => option.queryField -> "1")

    val searchParams = query.fold(Vector.empty[(String, Option[String])]): q =>
      Vector(
        "what" -> q.what,
        "what_and" -> q.what_and,
        "what_phrase" -> q.what_phrase,
        "what_or" -> q.what_or,
        "what_exclude" -> q.what_exclude,
        "title_only" -> q.title_only,
        "where" -> q.where,
        "distance" -> q.distance.map(_.toString),
        "max_days_old" -> q.max_days_old.map(_.toString),
        "category" -> Option(q.category),
        "sort_dir" -> q.sort_dir.map(_.value),
        "sort_by" -> q.sort_by,
        "salary_min" -> q.salary_min.map(_.toString),
        "salary_max" -> q.salary_max.map(_.toString),
        "company" -> q.company
      )

    (searchParams ++ locationParams ++ toggleParams).collect:
      case (key, value: String) => (key, value)
      case (key, Some(value))   => (key, value)

  /** Perform a GET, turning transport failures into a failed Future so that a
    * `Result` consumer only ever has to handle the Future itself.
    *
    * @param url
    *   The endpoint to call
    * @param params
    *   The query string of the request
    * @return
    *   A Future of the response
    */
  private def send(
      url: String,
      params: Seq[(String, String)]
  )(using
      ExecutionContext
  ): Future[Response] =
    Future(
      requests.get(
        url = url,
        params = params.toMap,
        check = false
      )
    )

  /** Read a JobSearchResults from a body of JSON text
    *
    * @param json
    *   Json string encoding a JobSearchResults
    * @return
    *   The JobSearchResults encoded by `json`
    */
  private def readJobSearchResults(json: String): Try[JobSearchResults] =
    Try(read(json))

  /** Read a Categories from a body of JSON text
    *
    * @param json
    *   JSON text encoding a Categories
    * @return
    *   The Categories encoded by `json`
    */
  private def readCatagories(json: String): Try[Categories] =
    Try(read(json))

  /** Map a response onto the value it represents, keeping error bodies on the
    * `Left` side rather than throwing at the caller.
    *
    * @param response
    *   The response from Adzuna
    * @param read
    *   The success body decoder for the endpoint being called
    * @return
    *   Either Adzuna's error, or the decoded response body
    */
  private def decode[T](
      read: String => Try[T]
  )(
      response: Response
  ): Either[ApiError, T] =
    val body = response.text()

    if response.statusCode == 200 then
      read(body) match
        case Success(result) => Right(result)
        case Failure(reason) =>
          reason.printStackTrace()
          Left(
            ApiError(
              exception = s"000: throw",
              display =
                Some(s"${reason.getClass.getSimpleName}: ${reason.getMessage}"),
              doc =
                Some(s"""${reason.getClass.getSimpleName}: ${reason.getMessage}
                        |Exception thrown while parsing JSON.
                        |Stack trace:
                        |${reason.getStackTrace.mkString("  ", "\n  ", "")}
                        |""".stripMargin)
            )
          )
    else Left(errorFrom(body, response))

  /** Read an Adzuna error body. Every endpoint shares the same error shape, so
    * a body that doesn't match it is described from the HTTP status instead of
    * being allowed to throw out of `decode`.
    *
    * @param body
    *   The raw error response body
    * @param response
    *   The response the body came from
    * @return
    *   An error describing why Adzuna rejected the request
    */
  private def errorFrom(body: String, response: Response): ApiError =
    Try(read[ApiError](body)) match
      case Success(error) => error
      case Failure(_)     =>
        ApiError(
          exception = s"HTTP ${response.statusCode}",
          display = Some(body),
          doc = None
        )
