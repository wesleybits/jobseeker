## Dev Environment
- For builds, use `mill`
- Current configured modules are `theater` and `jobseeker`
  - `theater` contains an implementation of actors and async graph processing streams
  - `jobseeker` is a command-line application that searches and scores jobs based on a profile
- To compile, run `mill <module>.compile`
- For tests, use `mill <module>.test`
  - To test a specific suite, provide the fully-qualified name for the suite you wish to run
    - For example, to run theater's Stream tests, run `mill theater.test theater.StreamSuite`
- To find files, use `find`
- For text searches, use `ack`
- To get a sense of the directory structure, use `tree`

## General instructions
- Keep your responses terse
- Avoid overthinking
- Only perform tasks the user asked of you, and nothing more
