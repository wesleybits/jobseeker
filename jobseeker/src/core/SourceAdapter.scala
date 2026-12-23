package jobseeker.core

import java.security.MessageDigest
import scala.jdk.CollectionConverters.*
import scala.concurrent.Future
import scala.concurrent.ExecutionContext

/** The root type for source adapter configs.
  *
  * @param tag
  *   Every configuration has a tag string, to help source where each job post
  *   is coming from. This helps with tuning search parameters.
  */
trait SourceAdapterConfig[Query]:
  def tag: String
  def query: Query

/** The baseline operations of all source adapters. They need the ability to
  * perform a basic data fetch, and then extract that fetch into a collection of
  * JobPostings and ExtractionFailures.
  *
 * Important type parameters include:
  *   - `FetchT`: The datatype of the entire fetched batch, including any
  *     wrapper metadata that may be included in the fetch
  *   - `PostT`: The datatype of an individual unextracted post
  *
  * Extraction problems are collected into the top-level `ExtractFailure`
  * (see `PipelineWrappers.scala`), which references failed raw posts by
  * stable ID; `Raws` remains the source of truth for payloads.
  *
  * ## Implementation notes:
  *   1. `makeRawBytes` must be stable and reversible. A good test for this is
  *      to take raw bytes made from a PostT, and see if you can parse an
  *      identical PostT from it.
  *   2. It's OK to let `fetch` throw. Our processing streams are durable enough
  *      to handle errors like that. Look to stderr, or override
  *      `ExexutionContext.reportFailure` to pick these up.
  *   3. `extract` must never throw. Instead, collect any problems extracting
  *      JobPosting fields into a Vector[ExtractFailure], carried in the
  *      returned `Extracted`.
  */
trait SourceAdapter[FetchT, PostT]:

  /** Get the stable ID from a PostT. Uses `makeRawBytes` to get the PostT's
    * hash digest bytes.
    *
    * @param raw
    *   The raw PostT to hash a stable ID from
    * @return
    *   The stable ID, hashed from the raw return structures from `fetch`
    */
  final def makeStableId(raw: PostT): Vector[Byte] =
    MessageDigest
      .getInstance("SHA-256")
      .digest(makeRawBytes(raw).toArray)
      .toVector

  /** Take a PostT and extract the raw bytes that represent it. If PostT can be
    * represented in JSON, then render the JSON string first and then get the
    * bytes from that. If PostT represents an HTML document, then just extract
    * the bytes of the full document text, including tags. If it's output from a
    * database, then it may be represented as JSON, so render the JSON string of
    * the structure and extract the bytes from that text.
    *
    * This must not throw.
    *
    * @param post
    *   The Post we're extracting bytes from
    * @return
    *   The byte vector of the post. It's required that an identical post can be
    *   stabily parsed from the return value.
    */
  def makeRawBytes(post: PostT): Vector[Byte]

  /** Fetch a batch of job posts. This should be async and non-blocking, so
    * it returns a Future instead of a bare FetchT
    *
    * The fetch result is wrapped in a `Raws`, carrying the config's tag
    * alongside the payload, so the batch can be traced back to the
    * configuration that produced it and flow through the pipeline.
    *
    * It's OK for this to throw.
    *
    * @return
    *   A future Raws wrapping the fetched payload
    */
  def fetch()(using ExecutionContext): Future[Raws[FetchT]]

  type Extraction = Future[Extracted]
  /** Extract an Extracted from a Raws.
    *
    * This must not throw. If there are any extraction errors, then include
    * these in the Extracted's failures as a Vector[ExtractFailure].
    *
    * The Raws carries the config tag alongside the payload, so extraction
    * can stamp postings with source attribution without reading it back
    * from the payload.
    *
    * @param content
    *   The Raws to extract JobPostings from
    * @return
    *   The extracted JobPostings, alongside any ExtractFailures that
    *   occurred during processing.
    */
  def extract(content: Raws[FetchT]): Extraction


  /**
    * This calls an LLM, or should call one, in order to extract information from
    * a body of text that we would ordinarily not be able to do with raw,
    * language-agnostic determinisitic processing. This is optional in the event
    * where deterministic processing is inadequate, like if the job description
    * is entirely in natural language, or if we're extracting data from arbitrary
    * HTML.
    *
    * If this is unnessary, then the default implementation provided will just
    * return the deterministic baseline without busying an LLM, so implementing.
    * this is purely optional.
    *
    * @param content
    *   The content from the source
    * @param deterministic
    *   What we were able to produce determinsitically, as a reference to the 
    *   NLP processor.
    * @return
    *   The refined JobPosting.
    */
  def nlpExtractor(
      content: FetchT,
      deterministic: JobPosting
  )(using
      ExecutionContext
  ): Future[JobPosting] =
    Future.successful(deterministic)
