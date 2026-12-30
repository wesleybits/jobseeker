package ollama

import java.net.URI

case class Config(host: String, port: Int):
  protected[ollama] def uriOf(path: String): URI =
    URI.create(s"http://$host:$port$path")

