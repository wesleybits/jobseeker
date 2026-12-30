package ollama

import schemas.*
import upickle.default.*
import scala.concurrent.{Future, ExecutionContext}

class Client(config: Config):
  import http.given
  import schemas.given

  def systemOne(payload: SystemOneRequest)(using ExecutionContext): Future[SystemOneResult] =
    http.post[APIError, SystemOneResult, SystemOneRequest](
      config.uriOf("/v1/systemone"),
      payload
    )

