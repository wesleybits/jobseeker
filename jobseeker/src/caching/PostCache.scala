package jobseeker.caching

import jobseeker.core.*

import scala.util.{Try, Success, Failure}

/** An error involving our persistance functionality
  *
  * @param path
  *   File path to the SQLite database we tried to use
  * @param reason
  *   Human-readable reason of what failed
  */
case class CacheError(path: String, reason: String)
    extends Exception(s"CacheError($path): $reason")

class JobPostingCache(config: CacheConfig):
  /** Checks if our database exists and has the right schema. If the database does not
    * exist, we'll create it and fill in the correct schema.
    *
    * @return
    *   - if it exists and the schema is correct: returns Success(true)
    *   - if it exists and the schema is wrong: returns
    *     Failure(CacheError(<db path>, <description of error>))
    *   - if the file needed to be created and schema filled, return Try[True],
    *     with Failure containing the thrown exception
    */
  def init(): Try[Boolean] = ???

  /** Saves JobPostings to our SQLite cache.
    *
    * @param posts
    *   The posts to save.
    * @return
    *   The posts that got saved.
    */
  def save(posts: Vector[JobPosting]): Try[Vector[JobPosting]] = ???

  /** Takes a vector of stable IDs and loads the associated posts from our SQLite cache
    *
    * @param ids
    *   The IDs to search for
    * @return
    *   The JobPostings we were able to find
    */
  def load(ids: Vector[Vector[Byte]]): Try[Vector[JobPosting]] = ???

  /** Takes a vector of posts and filters out those that already appear in our cache.
    *
    * @param posts
    *   The posts to filter
    * @return
    *   Unique posts that didn't show up in the database
    */
  def filterDuplicates(posts: Vector[JobPosting]): Try[Vector[JobPosting]] = ???

