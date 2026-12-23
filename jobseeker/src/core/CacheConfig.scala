package jobseeker.core

/** Cache database configuration.
  *
  * @param databaseFile
  *   Default is the private :memory: database. If defined, value needs to be
  *   valid relative path to a database file, or somplace where we would like
  *   one to be.
  */
case class CacheConfig(databaseFile: Option[String] = None):
  def jdbcUrl: String = 
    databaseFile.fold("jdbc:sqlite::memory:"): filepath =>
      s"jdbc:sqlite:file:${filepath}"
