package jobseeker.core

/**
  * A general job post data structure. This will have everything needed to
  * consider a job post for an open position, track specific posts to a source,
  * to perform duplication removal for posts that were analized
  * previously, and do draft reasonable cover letters and resumes for
  * applications.
  *
  * @param attendance
  *   Attendance type: on-site, hybrid, or remote
  * @param compensation
  *   Either unlisted, a salary, salary range, or hourly wage
  * @param description
  *   Open string, the job post contents
  * @param hiringCompany
  *   Information on the hiring company, their name, business, and website
  * @param jobType
  *   Fulltime or contract
  * @param location
  *   City, state/province, and country (either USA, Canada, or GB)
  * @param rawText
  *   The raw unparsed text of the job application to use for debugging data
  *   extraction techniques, and hashing a useful stableId for duplication
  *   removal
  * @param source
  *   A source type (currently Adzuna, Email, RSS) with the config-provided
  *   tag name and optional address/url
  * @param stableId
  *   A hash (SHA2) of the rawText to help make duplicates faster to filter
  *   out.
  * @param title
  *   The job post title, which would also be the title of the open
  *   position
  * @param jobPostUrl
  *   URL of the job description itself
  */
case class JobPosting(
    attendance: Attendance,
    compensation: Compensation,
    description: String,
    hiringCompany: Company,
    jobType: JobType,
    location: Location,
    rawText: String,
    source: Source,
    stableId: Vector[Byte],
    title: String,
    jobPostUrl: String
)

/**
  * A location that contains a city name, federal jurisdiction, and country.
  *
  * @param city
  *   Name of a city
  * @param federalJurisdiction
  *   The federal jursidiction (state/province)
  * @param country
  *   The country (USA/Canada/Great Britain)
  */
case class Location(
    city: String,
    federalJurisdiction: Jurisdiction,
    country: Country
)

/**
  * Company info
  *
  * @param name
  *   Comany name
  * @param business
  *   Business type the company engages in (biotech, manufacturing,
  *   cybersecurity, entertainment, etc)
  * @param website
  *   URL to the company website
  * @param country
  *   Company's country of operation
  */
case class Company(
    name: String,
    business: String,
    website: String,
    country: Country
)

/**
  * Source information
  */
enum Source {
/**
  * Adzuna source info
  *
  * @param sourceTag
  *   A config-provided string naming this particular source
  */
  case Adzuna(sourceTag: String)

  /**
    * Email source info
    *
    * @param sourceTag
    *   A config-provided string naming this particular source
    * @param address
    *   Email address this source searched
    */
  case Email(sourceTag: String, address: String)

  /**
    * RSS source info
    *
    * @param sourceTag
    *   config-provided string naming this particular source
    * @param url
    *   URL to the RSS feed scraped
    */
  case RSS(sourceTag: String, url: String)
}

/**
  * Job type: full-time vs contract
  */
enum JobType {
  /**
    * full-time employment. stay here until retirement
    */
  case FullTime

  /**
    * contracted employment. stay here for a fixed duration
    *
    * @param termDuration
    *   How long the contract lasts
    * @param units
    *   Time unit termDuration is expressed in
    */
  case Contract(termDuration: Int, units: ContractTermUnit)
}

/**
  * For contract JobTypes, units the contract term is listed in, like 5
  * months, or 2 years.
  */
enum ContractTermUnit {
  case Days
  case Weeks
  case Months
  case Years
}

/**
  * Attendance: on-site, hybrid, and remote
  */
enum Attendance {
  case OnSite
  case Hybrid
  case Remote
}

/**
  * Compensation type and amount
  */
enum Compensation {
  /**
    * For when the job post doesn't list compensation
    */
  case Unlisted

  /**
    * For when the post offers an hourly wage
    *
    * @param usd
    */
  case Wage(usd: Int)

  /**
    * For when the job post offers a strict salary
    *
    * @param usd
    *   Amount in USD. If listed under a different amount, convert
    */
  case Salary(usd: Int)

  /**
    * When salary is listed as a range
    *
    * @param min
    *   Minimum offered
    * @param max
    *   Maximum offered
    */
  case SalaryBounded(min: Int, max: Int)
}

/**
  * Federal jurisdiction type and name
  */
enum Jurisdiction {
    /**
    * For when it's a state
    *
    * @param name
    *   The name of the state
    */
  case State(name: String)

  /**
    * For when it's a province
    *
    * @param name
    *   Name of the province
    */
  case Province(name: String)

  /**
    * Confusingly, Great Britain's federal jurisdictions are called
    * "countries", but they're not independent nations. This is for that
    * case.
    *
    * @param name
    *   Name of the "country" (like Wales or Scotland)
    */
  case Country(name: String)
}

/**
  * English-speaking countries I'm willing to work in.
  */
enum Country {
  case USA, GreatBritian, Canada
}
