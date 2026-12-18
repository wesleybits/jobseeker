package jobseeker.core

import upickle.default.*

/** English-speaking countries I'm willing to work in.
  */
enum Country derives ReadWriter:
  case US, UK, CA
