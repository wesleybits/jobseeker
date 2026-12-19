package jobseeker.core

case class CacheConfig(databaseFile: String):
  def jdbcPath: String = s"jdbc:sqlite:${databaseFile}"
