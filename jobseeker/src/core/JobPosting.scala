package jobseeker.core

case class JobPosting(
    attendance: Attendance,
    compensation: Compensation,
    description: String,
    hiringCompany: Company,
    jobType: JobType,
    location: Location,
    rawText: String,
    source: Source,
    stableId: String,
    title: String,
    jobPostUrl: String
)

case class Location(
    city: String,
    federalJurisdiction: Jurisdiction,
    country: Country
)

case class Company(
    name: String,
    business: String,
    website: String
)

enum Source {
  case Adzuna(sourceTag: String)
  case Email(sourceTag: String, address: String)
  case RSS(sourceTag: String, url: String)
}

enum JobType {
  case FullTime
  case Contract(termDuration: Int, units: ContractTimeUnit)
}

enum ContractTimeUnit {
  case Days
  case Weeks
  case Months
  case Years
}

enum Attendance {
  case OnSite
  case Hybrid
  case Remote
}

enum Compensation {
  case Unlisted
  case Salary(usd: Int)
  case SalaryBounded(min: Int, max: Int)
  case Hourly(usd: Int)
}

enum Jurisdiction {
  case State(name: String)
  case Province(name: String)
  case County(name: String)
}

enum Country {
  case USA, GB, CAN
}
