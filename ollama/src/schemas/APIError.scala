package ollama.schemas

import upickle.default.*

case class APIError(message: String) derives Reader
