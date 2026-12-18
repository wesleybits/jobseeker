package jobseeker.core.remotely.schemas

import upickle.default.ReadWriter

/** The error response body shared by every Remotely endpoint. Corresponds to
  * the Error schema.
  *
  * Every failing request on the job-listings endpoints returns this same
  * structure:
  *   - 400: a pagination parameter was not an integer or fell outside its range
  *     (error_code: invalid_parameter)
  *   - 404: no published listing matches that slug (error_code: not_found)
  *   - 429: rate limit exceeded (error_code: rate_limit_exceeded)
  *
  * Named ApiError (rather than Error) to avoid confusion with Java's
  * java.lang.Error.
  *
  * @param error
  *   Human-readable message, same value as `message`. Present since v1
  *   (required)
  * @param error_code
  *   Stable machine-readable code to branch on (required)
  * @param message
  *   Human-readable message (required)
  * @param hint
  *   How to resolve the error
  * @param status
  *   HTTP status code, repeated in the body (required)
  * @param documentation_url
  *   Human-readable API documentation
  * @param openapi_url
  *   This specification
  */
case class ApiError(
    error: String,
    error_code: String,
    message: String,
    hint: Option[String] = None,
    status: Int,
    documentation_url: Option[String] = None,
    openapi_url: Option[String] = None
) derives ReadWriter

/** The machine-readable error codes the API defines, for callers that want to
  * branch on a typed value instead of the raw wire string.
  */
enum ApiErrorCode:
  case InvalidParameter, NotFound, UnknownEndpoint, RateLimitExceeded

given ReadWriter[ApiErrorCode] = upickle
  .readwriter[String]
  .bimap(
    {
      case ApiErrorCode.InvalidParameter => "invalid_parameter"
      case ApiErrorCode.NotFound         => "not_found"
      case ApiErrorCode.UnknownEndpoint  => "unknown_endpoint"
      case ApiErrorCode.RateLimitExceeded => "rate_limit_exceeded"
    },
    {
      case "invalid_parameter"    => ApiErrorCode.InvalidParameter
      case "not_found"            => ApiErrorCode.NotFound
      case "unknown_endpoint"     => ApiErrorCode.UnknownEndpoint
      case "rate_limit_exceeded"  => ApiErrorCode.RateLimitExceeded
    }
  )

/** Parse Remotely's wire error_code string. Falls back to UnknownEndpoint for
  * any code outside the documented set, since the API may add codes later.
  *
  * @param wire
  *   The raw string from the error body
  * @return
  *   The parsed code
  */
object ApiErrorCode:
  def fromWire(wire: String): ApiErrorCode =
    wire match
      case "invalid_parameter"   => InvalidParameter
      case "not_found"           => NotFound
      case "rate_limit_exceeded" => RateLimitExceeded
      case _                     => UnknownEndpoint