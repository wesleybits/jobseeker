package jobseeker.source

import java.nio.charset.StandardCharsets

import scala.concurrent.{Future, ExecutionContext}
import scala.util.{Try, Success}

import upickle.default.{write}

import jobseeker.core.remotely.schemas, schemas.given, schemas.{JobListing}
import jobseeker.core.remotely.{Client, Config, WorkModel}
import jobseeker.core.*

/** Source adapter for the Remotely job listings API.
  *
  * Remotely's list endpoint only supports pagination (`offset`/`limit`), so
  * this adapter fetches pages and applies the config's QueryConfig refinements
  * client-side before extracting JobPostings. Extraction itself is stubbed:
  * field mapping onto the core model is documented per method, but not yet
  * implemented.
  */
class Remotely(config: Config) extends SourceAdapter[schemas.JobListingsResponse, schemas.JobListing]:
  private val client = Client(config)

  /**
    * Take a core.remotely.schemas.JobListing, render it to JSON, and extract
    * UTF-8 bytes of it.
    *
    * @param post
    *   The schemas.JobListing structure to get the bytes of
    * @return
    *   The UTF-8 array of bytes
    */
  def makeRawBytes(post: schemas.JobListing): Vector[Byte] =
    write(post)
      .getBytes(StandardCharsets.UTF_8)
      .toVector

  /**
    * Given a Config, fetch job posts. Implementation must never throw.
    *
    * TODO: walk pages until QueryConfig.targetMatches refined listings have
    * been collected, and drop listings that fail the refinement pass
    * (keywords, categories, work models, job types, seniorities, salary
    * range, currencies, locations, companies, expiry). Currently fetches a
    * single page with the API's default pagination and returns it unrefined.
    *
    * @param config
    *   A config object that determines what we're searching for, and how to
    *   get it.
    * @return
    *   An async fetching of the requested job posts.
    */
  def fetch()(using ExecutionContext): Future[schemas.JobListingsResponse] = ???

  /**
    * Extract data from `content` to fill a JobPosting, with what failed as a
    * Vector[ExtractFailure]
    *
    * TODO: apply the QueryConfig refinement pass over the fetched listings
    * before extraction, and fetch each kept listing's detail endpoint for its
    * full HTML description.
    *
    * @param content
    *   What to extract from
    * @return
    *   Both the successfully extracted JobPostings, with what failed
    *   extraction
    */
  def extract(content: schemas.JobListingsResponse): Extraction = ???
