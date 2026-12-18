package jobseeker.core

import upickle.default.*

/** Worker profile. We'll be using this for scoring, and to provide background
  * data for generating draft resumes and cover letters.
  *
  * @param name
  *   Name of the worker
  * @param phoneNumber
  *   Worker's phone number in the format \+\d{1,3}\d{11}
  * @param emailAddress
  *   Worker's personal email address
  * @param location
  *   Worker's current location of residence
  * @param workHistory
  *   Work history. See `PriorJob` for details on each element
  * @param sideProjects
  *   Relavent side projects the worker worked on. This should illustrate what
  *   tech they have a working knowledge of.
  * @param education
  *   Worker's education history and what accrediations they earned
  * @param willingToMoveTo
  *   The worker is willing to move to certain locations. If this is empty, the
  *   worker is unwilling to move at all
  */
case class WorkProfile(
    name: String,
    phoneNumber: String,
    emailAddress: String,
    location: Location,
    workHistory: Vector[PriorJob],
    sideProjects: Vector[PublicProject],
    education: Vector[Education],
    willingToMove: Vector[Place]
) derives ReadWriter

/** Represents a prior workplace
  *
  * @param title
  *   Title held
  * @param description
  *   Short description of the job
  * @param company
  *   Company worked for
  * @param startDate
  *   When job started
  * @param endDate
  *   When job ended, if at all
  * @param projects
  *   List of private projects worked on
  */
case class PriorJob(
    title: String,
    description: String,
    company: Company,
    startDate: MonthYear,
    endDate: Option[MonthYear],
    projects: Vector[PrivateProject]
) derives ReadWriter

/** Represents time in education
  *
  * @param institution
  *   The institution type, name, and location
  * @param attendanceStart
  *   When lessons started
  * @param attendanceEnd
  *   When lessons ended
  * @param degree
  *   Degree or accredidation earned
  */
case class Education(
    institution: Institution,
    attendanceStart: MonthYear,
    attendanceEnd: MonthYear,
    degree: Degree
) derives ReadWriter

/** An institution of learning
  */
enum Institution derives ReadWriter:

  /** A high school
    *
    * @param name
    * @param location
    */
  case High(name: String, location: Location)

  /** A vocational school
    *
    * @param name
    * @param location
    */
  case Vocational(name: String, location: Location)

  /** A community, or junior, college
    *
    * @param name
    * @param location
    */
  case JrCollege(name: String, location: Location)

  /** A 4 - 7 year university
    *
    * @param name
    * @param location
    */
  case University(name: String, location: Location)

  /** A programming or other job-skill bootcamp
    *
    * @param name
    * @param location
    */
  case BootCamp(name: String, location: Location)

/** The type and title/major of a degree or accrediation
  */
enum Degree derives ReadWriter:

  /** for High School degrees
    */
  case HighSchool

  /** For vocational degrees
    *
    * @param vocation
    */
  case Vocational(vocation: String)

  /** For professional certificates
    *
    * @param title
    */
  case Certificate(title: String)

  /** For associates degrees
    *
    * @param major
    *   Name of the course completed
    */
  case Associates(major: String)

  /** For a bachellors degree
    *
    * @param college
    *   Name of the college attended (Art, Science, Philosophy)
    * @param major
    *   Name of the major completed
    */
  case Bachellors(college: College, major: String)

  /** For a masters degree
    *
    * @param college
    *   Name of the college attended (Art, Science, Philosophy)
    * @param major
    *   Name of the major completed
    */
  case Masters(college: College, major: String)

  /** For a docterates degree
    *
    * @param college
    *   Name of the college attended (Art, Science, Philosophy)
    * @param major
    *   Name of the major completed
    */
  case Doctorate(college: College, marjo: String)

/** Common colleges that make up a university
  */
enum College derives ReadWriter:
  case Art, Science, Philosophy

/** Month/Day tuple for general dates
  *
  * @param month
  * @param year
  */
case class MonthYear(month: Month, year: Int) derives ReadWriter

/** An enumeration of the 12 months
  */
enum Month derives ReadWriter:
  case Jan, Feb, Mar, Apr, Jun, Jul, Aug, Sep, Oct, Nov, Dec
