# Jobseeker

- Jobseeker is a simple CLI utility that matches a worker's profile with one
  or more jobs.
  - `jobseeker/src/core` contains baseline structures, types, and external API
    client objects.
  - `jobseeker/src/source` contains implementations of `SourceAdapter`s
  - `jobseeker/test/src` contains tests
  - `jobseeker/test/src/fixtures` contains test fixtures
- It is written in using Scala 3, specifically version 3.9.0
  - Use whitespace-significant syntax.
- Builds are handled with `mill` version `1.3.1`
  - Always run `mill` with the `--no-server` tag. Otherwise the command won't
    return on it's own.
  - The only build spec lives in `build.mill`
  - The build spec is managed by the user only. Do not edit, delete, or
  replace this file.
- Jobseeker comes with a simple actor and graph processing library called Theater.
  - You will not need to touch this module.
  - The user will specify when you'll need to use it.
- The development environment is Windows 11. You get a headless COM-based
  terminal to run commands in.
  - Your terminal supports pipes and output redirection
  - Your terminal will only expose what comes through stdout; stderr isn't
    exposed to you.
  - If you need stderr output, the `2>&1` redirect is supported to add stderr
    to stdout.

## Agent/User Agreement

- The User agrees to not touch the filesystem while you're working.
- Stop and raise it if you doubt the project's state.
- Re-read files you're about to edit or write code against, rather than
  trusting an attachment as current.

## Useful Commands

- To build jobseeker, use `mill --no-server jobseeker.compile 2>&1`
- To run Jobseeker's tests, run `mill --no-server jobseeker.test 2>&1`
- When working on a specific batch of tests, the user will provide a command
to run just those tests.

## On Writing Tests

- Tests must always be able to run in completely isolated environments.
  - If this isn't possible, list the required fixtures that the user needs to
    provide you instead of tests.
- Tests need to be useful and meaningful.
- Base tests solely on documented behaviors, never on implementation
  specifics. You'll be asked to write tests on stubbed or incomplete
  implementations sometimes. These tests will be used later to ensure stub
  implementations match documented behaviors.

## Installed Utilities

- `jq` is installed to query JSON structures, or pretty-print it for human
  consumption.
- `ack` is installed for text searching, in the event your grep search tool
  isn't enough
- `find` is installed to find files in a directory tree
- `Powershell 7` is installed to cover for what isn't provided
- `sqlite3` is available for DB manipulation and SQL testing
