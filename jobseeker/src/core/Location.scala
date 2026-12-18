package jobseeker.core

import upickle.default.*

/** Represents a location of a service or company
  */
sealed trait Location derives ReadWriter

/** The service or company has no listed address, and does all their business
  * online.
  *
  * @param url
  *   Url to the services's main operations
  */
case class Online(url: String) extends Location

/** A location that contains a city name, federal jurisdiction, and country.
  *
  * @param city
  *   Name of a city
  * @param federalJurisdiction
  *   The federal jursidiction (state/province)
  * @param country
  *   The country (USA/Canada/Great Britain)
  */
case class Place(
    city: String,
    federalJurisdiction: Jurisdiction,
    country: Country
) extends Location
