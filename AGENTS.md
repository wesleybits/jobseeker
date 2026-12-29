# The Projects

- `./jobseeker` is a CLI application that mixes graph processing with LMM integrations
to find jobs that match a worker's profile
- `./theater` is a homespun graph processing and actors library
- `./ollama` is an integration library for Ollama's localhost REST API

## Useful Commands

- To build jobseeker, use `mill --no-server jobseeker.compile 2>&1`
- To run Jobseeker's tests, run `mill --no-server jobseeker.test 2>&1`

## On Writing Tests

- Tests must always be able to run in completely isolated environments.
  - If this isn't possible, list the required fixtures that the user needs to
    provide you instead of tests.
  - An exception to this is testing using the Ollama REST API. These should be
    live tests, since Ollama is a part of the development environment.
- Tests must always check a module or feature for conformance with documentation.
- Base tests solely on documented behaviors, never on implementation specifics.

## Installed Utilities

- `jq` is installed to query JSON structures, or pretty-print it for human
  consumption.
- `ack` is installed for text searching, in the event your grep search tool
  isn't enough
- `find` is installed to find files in a directory tree
- `Powershell 7` is installed to cover for what isn't provided
- `sqlite3` is available for DB manipulation and SQL testing
