package jobseeker.core.remotely

import scala.concurrent.{Future, ExecutionContext}
import scala.util.{Failure, Success, Try}
import schemas.*, schemas.given

import requests.*
import upickle.default.*

/** An abstraction over the Remotely job listings API. Since we're only using
  * this to look up job posts, we only interface with the two job-listings
  * endpoints:
  *   - GET /api/v1/job-listings (paged collection)
  *   - GET /api/v1/job-listings/{slug} (single listing, with full description)
  *
  * No authentication is required. Requests are rate limited to 100 per minute
  * per IP; over the limit the API returns 429 with its standard error body.
  *
  * @param config
  *   The connection configuration. See `./Config.scala` for the schema and
  *   details.
  */
final class Client(config: Config):

  /** Fetch one page of published job listings.
    *
    * The Remotely API doesn't filter server-side beyond pagination, so the
    * config's QueryConfig refinements are NOT applied here; every filter is
    * applied downstream to the returned pages.
    *
    * @param offset
    *   Number of records to skip. Must not exceed the total record count.
    * @param limit
    *   Number of records to return per page, between 1 and 100.
    * @return
    *   Either the error sent back by Remotely, or a page of job listings. In
    *   the future.
    */
  def jobListings(
      offset: Int = 0,
      limit: Int = 100
  )(using ExecutionContext): Client.Result[JobListingsResponse] =
    val url = s"${config.rootUrl}/api/v1/job-listings"
    val params = Seq("offset" -> offset.toString, "limit" -> limit.toString)

    Client.send(url, params)
      .map(Client.decode(Client.readJobListingsResponse))

  /** Fetch a single job listing, including its full HTML description and the
    * link to apply.
    *
    * @param slug
    *   The listing's slug, from the `slug` field of the list endpoints.
    * @return
    *   Either the error sent back by Remotely (a listing that has expired or
    *   been unpublished returns 404), or the job listing. In the future.
    */
  def jobListing(slug: String)(using ExecutionContext): Client.Result[JobListingResponse] =
    val url = s"${config.rootUrl}/api/v1/job-listings/$slug"

    Client.send(url, Seq.empty)
      .map(Client.decode(Client.readJobListingResponse))

object Client:
  type Result[T] = Future[Either[ApiError, T]]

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
  )(using ExecutionContext): Future[Response] =
    Future(
      requests.get(
        url = url,
        headers = Map("Accept" -> "application/json"),
        params = params.toMap,
        check = false))

  /** Read a JobListingsResponse from a body of JSON text
    *
    * @param json
    *   Json string encoding a JobListingsResponse
    * @return
    *   The JobListingsResponse encoded by `json`
    */
  private def readJobListingsResponse(json: String): Try[JobListingsResponse] =
    Try(read(json))

  /** Read a JobListingResponse from a body of JSON text
    *
    * @param json
    *   Json string encoding a JobListingResponse
    * @return
    *   The JobListingResponse encoded by `json`
    */
  private def readJobListingResponse(json: String): Try[JobListingResponse] =
    Try(read(json))

  /** Map a response onto the value it represents, keeping error bodies on the
    * `Left` side rather than throwing at the caller.
    *
    * @param read
    *   The success body decoder for the endpoint being called
    * @return
    *   Either Remotely's error, or the decoded response body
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
              error = s"000: throw",
              error_code = "unknown_endpoint",
              message =
                s"${reason.getClass.getSimpleName}: ${reason.getMessage}",
              status = response.statusCode))
    else Left(errorFrom(body, response))

  /** Read a Remotely error body. Every endpoint shares the same error shape, so
    * a body that doesn't match it is described from the HTTP status instead of
    * being allowed to throw out of `decode`.
    *
    * @param body
    *   The raw error response body
    * @param response
    *   The response the body came from
    * @return
    *   An error describing why Remotely rejected the request
    */
  private def errorFrom(body: String, response: Response): ApiError =
    Try(read[ApiError](body)) match
      case Success(error) => error
      case Failure(exn)   =>
        exn.printStackTrace()
        ApiError(
          error = s"HTTP ${response.statusCode}",
          error_code = "unknown_endpoint",
          message = body,
          status = response.statusCode)
