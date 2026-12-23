package jobseeker.normalization

import jobseeker.persistence.DB
import jobseeker.core.JobPosting
import jobseeker.persistence.DB

class Normalizer(db: DB):
  /** Normalized a job posting
    * 
    * Normalization invloves the following:
    * - JobPosting.publishDate makes sense, meaning that it happened no sooner than the current moment.
    *   - This is an easily checked flaw. Posts that are published in the future are invalid.
    * - Text content of JobPosting have all HTML markup removed.
    *   - Same post from different sources may have different markup.
    * - Title and company name are normalized to title-case
    *   - Title-case for reporting and display reasons.
    *   - Seniority tokens are held on to, since a "Senior Developer" and "Principal Developer" are differnt jobs
    *
    * @param posting
    *   The job post to normalize
    * @return
    *   If it passes the publishDate filter, then the normalized post; if not, then None
    */
  def normalize(posting: JobPosting): Option[JobPosting] = ???
