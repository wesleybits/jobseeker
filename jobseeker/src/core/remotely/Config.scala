package jobseeker.core.remotely

import jobseeker.core.{SourceAdapterConfig}

case class Config(
  tag: String,
  query: QueryConfig = QueryConfig(),
  rootUrl: String = ""
) extends SourceAdapterConfig[QueryConfig]

case class QueryConfig(
  targetMatches: Int = 100,
)
