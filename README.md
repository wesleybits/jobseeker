# Jobseeker + Theater

Theater is a cheap, lightweight, low-powered, and exceedingly simple actor and
stream processing implementation. I would say it's not production-ready for
the sole fact that it's not nearly has feature-rich as Pekko or Akka. I didn't
even explicitly implement backpressure, and any backpressure behavior you might
see is purely a side-effect of how the actors were implemented in the simplest
possible way.

Jobseeker uses it to pull in job posts from online, build reports on top
matches, and drafts application artifacts for each top match.

Depends on Ollama-hosted local LLMs, specifically `tev1` and `Nanbeige 4.3`,
although different models can be configured.

I'm using this as an opportunity to learn how to handle LLMs, in both my
projects and my workflow. As much as I find plenty of discourse about why
I _should_ use AI for work, nobody talks about _how_ to do it, and where the
machine fits into my workflow. They just throw a new tool at me without
even explaining what to do with it, and expect me to have it mastered.

More documentation incoming as implementation matures. See [Thoughts and
Notes](./THOUGHTS_AND_NOTES.md) for an ongoing discussion on what I'm
doing, how well it's going, and other unfiltered etcetera.

## Configuring Your Environment

- Install a JDK 20. I'm using Graal, but I'm not particularly enforcing any
decisions on your part.
- Look over Mill installation instructions documented in
[Installation & IDE Setup](https://mill-build.org/mill/cli/installation-ide.html)
and get it set up. This project uses Mill 1.3.1.
- Get a copy of SQLite3. This isn't needed to build anything, but you'll want it
to test and debug any SQL bits you might want to introduce.
- And to run the thing, you'll need either a copy of Ollama ready and running.

## Agent Recommendations

None. Use whatever you like. For example: I'm bouncing between using Nanbeige
and Qwen 4, and think that Qwen 4 is a bit better at it. Weirdly, only a bit. I'm
focusing only on local LLM usage, since that's much more resource constrained, and
I won't pay a subscription to do something I'm doing for free.
