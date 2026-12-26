package jobseeker.dedupe

import jobseeker.core.{Company, JobPosting}

/** Computes the `dedupe_key` that groups postings into fuzzy duplicate
  * blocks, per `docs/DEDUPLICATION.md` section 4; details in
  * `docs/CACHE_SCHEMA.md` sections 4–5.
  *
  * The rules, in order:
  *   1. Unicode NFKC normalize.
  *   2. Lowercase.
  *   3. Strip trailing corporate suffixes from the company name: `inc`,
  *      `llc`, `ltd`, `corp`, `co`, `plc`, `gmbh`, `bv`, `sa`, `pty`.
  *      Matching is trailing-token only and punctuation-insensitive: a
  *      suffix is stripped only when it is the last word, and punctuation
  *      around and inside the name is removed before matching, so "Acme,
  *      Inc." and "Acme Inc." produce the same key.
  *   4. Collapse whitespace runs to a single space, trim.
  *   5. Join as `company \u001f title`. The separator cannot appear inside
  *      either component, so the key splits unambiguously.
  *
  * Seniority tokens (`senior`, `junior`, `staff`, `principal`, `iii`) and
  * title punctuation are deliberately preserved: "Software Engineer" and
  * "Senior Software Engineer" are different jobs in different comp bands.
  *
  * This object is completely pure — no database handle, no state. The key
  * is plain canonical text rather than a hash so it can be read in the CLI
  * and show why two rows did not merge.
  */
object DedupeKey:

  /** The normalization rule version this implementation declares, matching
    * the `dedupe_key_version` row of `schema_meta`. Bumped by hand whenever
    * the rules above change, so stored keys can be recognized as stale.
    */
  val version: String = "1"

  /** The separator joining company and title in a key. ASCII unit separator;
    * it cannot appear inside either component of a job posting's name fields.
    */
  val Separator: Char = '\u001f'

  /** Computes the dedupe key for a posting.
    *
    * The inputs are the canonical company name and the posting title. By
    * the time dedupe runs the normalizer has already stripped HTML and
    * title-cased both fields, but this function is self-sufficient: it
    * applies its own rules rather than relying on the normalizer's output.
    *
    * @param posting
    *   The posting whose company and title form the key
    * @return
    *   The canonical `company<SEP>title` key text
    */
  def apply(posting: JobPosting): String =
    apply(posting.hiringCompany.name, posting.title)

  /** Computes the dedupe key from a company name and a title.
    *
    * @param companyName
    *   The canonical company name, before canonicalization
    * @param title
    *   The job title, before canonicalization
    * @return
    *   The canonical `company<SEP>title` key text
    */
  def apply(companyName: String, title: String): String =
    canonicalizeCompany(companyName) + Separator + canonicalizeTitle(title)

  /** Canonicalizes the company component: NFKC normalize, lowercase, strip
    * trailing corporate suffixes, collapse whitespace, trim.
    */
  private def canonicalizeCompany(name: String): String =
    val base = nfkc(name).toLowerCase.replaceAll("[^\\p{L}\\p{N}]+", " ")
    val withoutSuffix = stripTrailingSuffix(base)
    collapseWhitespace(withoutSuffix)

  /** Canonicalizes the title component: NFKC normalize, lowercase, collapse
    * whitespace, trim. Punctuation inside the title is deliberately kept —
    * it is part of the title's identity, and seniority tokens survive.
    */
  private def canonicalizeTitle(title: String): String =
    collapseWhitespace(nfkc(title).toLowerCase)

  private def nfkc(text: String): String =
    java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFKC)

  private def collapseWhitespace(text: String): String =
    text.split("\\s+").filter(_.nonEmpty).mkString(" ")

  /** The suffix tokens this rule strips, under [[version]]. The nine listed
    * tokens are the whole contract; widening the set is a rule change that
    * bumps [[version]], not an implementation detail.
    */
  private val corporateSuffixes: Set[String] =
    Set("inc", "llc", "ltd", "corp", "co", "plc", "gmbh", "bv", "sa", "pty")

  /** Strips a trailing corporate suffix, if the name ends with one.
    * Matching is trailing-token only, so "Cooperative Bank" is untouched
    * and "Acme Co" loses only its final token.
    */
  private def stripTrailingSuffix(name: String): String =
    val words = name.split("\\s+").filter(_.nonEmpty)
    if words.length > 1 && corporateSuffixes.contains(words.last) then
      words.init.mkString(" ")
    else name