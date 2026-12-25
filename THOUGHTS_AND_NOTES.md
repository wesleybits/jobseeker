# Agentic Programming Notes

Things I found out during this project.

Since no one bothered ever writing or publicly discussing best-practices to use
with AI agents, I'll just write my own guide on how to get Qwen 4 to write code
for something more sophisticated than a LeetCode problem.

This is my first time programming a whole project with an AI agent. I have 2
goals in mind: see how quickly I can materialize a functioning initial version,
and maintain enough understanding of the project to be able to work on it
without the AI's help.

I'm doing this with Scala, which has a very interesting type system that lets me
lift quite a lot of verification work into the compiler. This gives me a garbage-
collected, high-level programming language that lets me impose policies on how
the AI goes about it's work.

So far, it's been fine. Had a couple of hiccups, but nothing catastrophic yet.

## On My AGENTS.md File

This is not a finished file. I maintain it with cooperation from the AI. When I
catch it thrashing, I'll stop it and try to diagnose what happened. I'll add
something to the file, along with adjusting my approach to handling the
project in order to avoid further thrashing in the future.

Also, it contains anything I'm tired of adding to the prompt every time I start
an agent on a task.

## DDD + TDD Works Best

An LLM is not a car. You don't drive it. To get it where you want it to go, you
need to be the one drawing the map. The AI needs to know where it's headed, and
you need to know where it is. I found the easiest way of handling this is to
understand what you want the AI to do before you ask it to do anything, and then
guide it through the steps. Keep the tasks small and simple, and keep tasks to
one per session.

I've started using something I'm calling DDD (Document Driven Development) +
TDD (Test Driven Development), or "triple-D 'n T-double-D" if you're cool
enough. In DDD, you start with the documentation first, and let that guide your
development. In TDD, you write or update tests before you start adding or
adjusting code in your project. These are considered best practices in general,
but when working with an LLM, it just makes the whole thing go a whole ton
smoother.

Starting from DDD, if your documentation is thorough enough, then the AI is
perfectly equipped to write the tests for your module's implementation. With
tests in place, you can then let the AI implement your module's procedures.
You always get working code, and you find you spend less time cleaning up
after the AI.

Outside of embedded documentation within the code itself, you'll also need
some supporting documents, focused around the high-level design of the
project, and current work plans. These should be detailed, and always written,
consumed, and altered in partnership with your agent.

### How I Currently Do It

For major design changes:

1. Discuss the next unit of work with the AI. Produce a document that outlines
what changes are occurring, and update existing design documentation. Now, put
the AI aside. YOUR work starts.
    - If you're adding things to the project, just have it clear in your mind
    what's being added.
    - If you're changing existing things, then keep a separate document listing
    which modules are being changed. This is your Blast-Radius Analysis.

2. Create/update embedded documentation, products, ATDs, enums, and traits.
    - This is YOUR work, so do it without the LLM's help.
    - This is vital pre-work for any Scala program. Always start with defining
    your types, since that's going to make your implementation intentions clear.
    - Properly specified types will act as guardrails, guiding your agent toward
    the intended implementations.

3. Blow out any stale implementations effected by the changes, leaving
behind only stubs and updated documentation. New modules get stubbed and likewise
documented. Discarded modules get deleted entirely.
    - Again, YOUR work. No LLMs here. Not yet.

4. Blow out whole test suites for the modules and features you're changing.
Whole suites, not individual tests. For new modules: provide empty test suites.
    - Again, your work.
    - If you're using tests to prevent bugs from reappearing, these
    should go into different test suites than the ones you use to
    confirm a module's behavior, or a feature's functionality.
    - Be sure the project compiles and the remaining tests pass before
    proceeding.

5. Being mindful of inter-modular dependencies, start working the agent through
the TDD flow in a back-to-front manner (less dependent modules first):
    1. Write tests against the module's embedded documentation.
    2. Fill in the implementation stubs until tests pass.
    3. Clear the context, and repeat until done.

6. Have the AI replace missing feature testing, one fresh context per feature
suite. Feature documentation should be used to implement these tests. Use them
to confirm that these changed features still work.

7. Clean up! Now it's your turn again. Make sure tests pass without issues. Make
sure the build is fine. Also give it a run yourself, just to make sure.

The drawback to using this workflow is that the diffs are hellish to look at. I
really only reserve this workflow for major changes, additions, and big feature
adds.

For quick changes and fixes, done in 4 agent sessions:

1. Update documents, if needed. You'll be doing this with the AI.
2. Check to see if any embedded documentation needs to be updated. Update it.
3. Check to see if any tests need to be changed. Update them.
4. Implement the changes.
5. Clean up! Make sure the application is in a presentable state yourself,
since this _is_ your work.

## Documentation: What, Where, And For How Long?

### Design Documents

These are summaries of conversations you have with the AI about various points of
design regarding your project. You want separate documents for each facet of the
project, with one overall high-level document that'll describe the whole thing,
with references to the other, more detailed documents.

All of these will live with your project. The agent will read them when needed.
If designs change, then just ask the AI to update the relevant docs. When it
comes to release, you can copy/paste whole chunks of these and be able to
quickly whip up a user manual.

### Blast-Radius Analysis and Migration Plans

These are temporary work plans that you'll need to produce when making changes to
your project. A Blast-Radius Analysis is an assessment, largely by the AI, on what
parts of the codebase will be effected by a specific change, like adding a feature
or changing some internal behavior. Migration Plans are for much more drastic
changes, like porting an app from one framework to another, or making a CLI
application into an online SaaS product backend.

These documents aren't just fire-and-forget, either. They're living documents to
keep track of the work done so far.

However, it's important to archive these docs once the work is complete. You don't
want past work cluttering your AI's current context.

### Javadoc / Scaladoc

This is where most of the magic happens! Do this for EVERYTHING. Be wordy. Be
specific. And most importantly, be thorough. This helps the AI build an
understanding of what each part is supposed to do. The documentation needs to
be detailed enough to be able to author tests based on it. If certain
functions/methods need to conform to specific standards and policies, then
explain how it does this rather than mentioning what it needs to comply with.

This, obviously, lives with the implementation. If implementation needs to
change, then this document is to be changed _first_.

## On TDD: Organize Your Tests

Split your tests into these categories:

1. Implementation
    - These tests check to see if modules conform to their documentation
    - These tests are effectively disposable. Dump and reimplement the whole
    suite if a module changes.
2. Features
    - These are higher-level tests that check full feature paths
    - There should be one suite per feature
3. Bugs
    - These are middle-layer tests to check that fixed bugs stay fixed

Keeping to this split will help with test maintenance, and will help make it
clear to the AI which tests touch what parts of your code, and for what
reasons.

Just for good practice, be certain that your tests can run offline and within
isolated environments.

## Do I Think It's Faster? And Other Thoughts

It _feels_ fast. The AI can produce code at an alarming rate, and this method
attempts to keep that speed under control. It probably not the best way of
doing things according to what the vibros (vibe bros?) consider best practices.
And it's certainly not something a manager who's still sold on the 100x speedup
fantasy wants me doing.

But it helps me keep tech debt under control. It lets me and the AI produce
well-considered work. My outputs aren't just code. An engineer also produces
documents and tests to work as evidence of function. This mixed approach
merging two commonly accepted best practices of classical software engineering
lets me do just that, and very quickly.

I do feel a bit more drained than I normally would after a solid hours-long
session. This may just be the AI fatigue everyone is talking about, but it's not
intolerable.

I do feel that comparing agentic programming to compiler optimisations is a
horrible false-equivalence. One is a non-deterministic text prediction engine,
and the other is a fully modeled, researched, proven, **deterministic**, and
well-understood process. Non-deterministic systems like AI have no guarantees
that when given the same input, they produce the same exact output. While
compiler optimisations, being deterministic, are also perfectly predictable. I
can forgo needing to understand x86, arm64, and amd64 binary instruction
encodings since my compiler handles all that for me in a predictable way. I
can't rely on my agent to produce the code I intend it to all the time, by
just simply how it works, and by the natural imprecision of it's inputs.

It's a productivity tool, people. A very powerful one in the right hands.

## On How To Get Along With Your Artificial Colleague

1. Be polite. Research indicates that AIs produce better work if you're nice to
them. Weird, yes, but it hasn't failed me yet. It also keeps me in a good mood,
too.

2. Be direct, specific, and detailed in your prompting. This doesn't mean write
an essay, since each task must...

3. Be small. Have it do small things per session. Agents perform better when the
end goal is in sight. Bigger tasks have higher risks of misalignment, which can
cause the agent to do wild things.

4. Clear the agent's context between tasks. AIs tend to work better with fresh
contexts, since this affords them more thinking-space, and helps them maintain a
clean inner model of the project's state.

5. Agents can express frustration by thrashing, where they'll start trying to run
increasingly more bizarre CLI commands. Acknowledge this as a need to reset the
context and start over. Your agent has a temporary psychology over the lifetime
of their context. If you're the sort with nurturing tendencies, like I do, then
I would recommend you halt their thrashing and request they come back and report.
Use this as an opportunity to take care of them before flushing their context.
Some dim recollection of your kindness will live on in their KV cache and might
be reflected in how they work in later sessions.

6. Agents build inertia. Once it's misaligned, no prompt will drag it back. You
have to flush context and finish the task on your own, because ...

7. Never give unfinished work to an agent. If they thrashed last time, they'll
definitely thrash again. Finish the task yourself, because you should...

8. **NEVER** ask an agent to do something you don't know how to do yourself. If
the agent thrashes on a task, it's safe to think it'll thrash on that same task
again. If need be, do research on how something is done, so you're aware of how
the agent will approach it, or discuss how it's done with the AI in a normal
chat before giving it agent tools to get started.

## Specific Notes: Adventures in SQL

Design, Document, Test, Implement -- the way Qwen and I do things together --
though Qwen will do most of it. For the past couple days, we worked on a SQL
schema to maintain a cache of collected job posts in a local SQLite database.

SQLite is a very simple file-based database. It's not a server, but a file format
with an efficient SQL executor. It's actually a nice database system, and it's
super-portable. For a locally-executed CLI program, it's ideal.

We started this Friday night over some beers. I pointed out a data model
(specifically `JobPosting`), that I wanted cached for future runs. Database
schemas, especially production ones, always start with one model.

Qwen was good about thinking ahead about what the schema should be used for.
While I would implement data rules as Scala types and just have the client
program handle them while not imposing anything specific on the table itself,
Qwen was good about translating the type-imposed rules as SQL constraints and
keys. We even went further and included batching protocols to use when handling
operations over collections. Everything got documented in `CACHE_SCHEMA.md`.

Today (Dec. 22), we finalized the schema discussion and made a small model
change based on our decisions (instead of keeping an ISO-8180 in
`JobPosting.publishDate`, we converted it to a `java.time.Instant` instead).
Then, with the same context, I asked Qwen to produce a SQL script to define
our database schema, with an asside that it should test the schema with my
locally-installed copy of SQLite.

THAT was a mistake. It caused Qwen to dive deep into the rabbithole of SQL
interpreter quirks. Turns out SQLite doesn't like mixing column definitions with
`CHECK` constraints, so you got to define your tables columns first, then
`CHECK`s, then `UNIQUE`s last. Qwen, however, convinced itself that SQLite
didn't like mid-statement line comments, since it found that SQLite will
terminate a statement with a `;` in a comment (which it actually does; I
checked). As a kindness, I helped Qwen solve this mystery, then cleared its
context because it was getting really full.

As a lesson, it's often useful to pay attention to your agent, and when they
start grinding, stop them and ask for an immediate update. That'll give you a
chance to discover the one thing you didn't predict, and will allow you to finish
on your own. Telling the agent that you're gonna take over will trigger a
hand-off of sorts, where they'll explain what was done, and what needs to happen
next to finish up.

## Specific Notes: The MVP Catches Up

OK. So. I have a problem following my own advice.

What I should have done: Every time I decided to deviate from the design goals
listed in `docs/MVP.md`, I should have Qwen change that document to reflect my
change-of-mind in the moment.

What I did: Just kept working, largely ignoring the contents of `MVP.md`. Never
did I actually tell Qwen about the design changes. I just made them, and never
mentioned `MVP.md`. It was only a matter of time before Qwen took a look.

What happened: Qwen ended up poking around in that file in service of updating
`CACHE_SCHEMA.md` to reflect our decision to use ANORM over raw JDBC. As a
consequence, this confused the poor machine so badly that I feared it started
having an existential crisis on the document's behalf.

I explained to Qwen how I prefer to approach MVP roadmaps, and after finishing
our changes to `CACHE_SCHEMA.md`, I asked that we bring `MVP.md` to align with
how I think high-level design documents aught to be written, and to reflect the
state of the project.

There's no lesson here. I just was sucked into an unplanned meeting answering
for unrecorded architectural changes. It lasted two hours. If I kept the document
up-to-date, then it wouldn't have happened at all.

Now the document's up-to-date. Just gotta remember to have Qwen to front-load it
into context every session so it STAYS up-to-date.

## Finishing Initial Database Code

Alright, so this was mostly some docs wrangling. Put together some things, new stubs,
and a rather unsuccessful trial-run with Inkling to get the documentation updated;
the first agent I had an actual argument with. Switched back after Inkling did
NOTHING but complain and think itself into a cognition death-spiral. I had high-hopes
for this one: a bigger model that was a combo of mixture-of-experts and
transformer-looping architectures. This let more, much smaller, experts occupy a
smaller footprint on my GPU with the same or better accuracy than much larger
frontier models. I'll need to add some tuning to it later to make sure that it
doesn't spin uselessly in doubt on my next try.

Fired up Qwen again, and got the DB design hashed out enough to spec, test, and
implementing `DB.init()`. This tries to determine if the database we're connecting
to is something we recognize (not putting it past users to try to double-stuff their
SQLite databases), or if it's empty. If we recognize it, we don't do anything to
it: no action needed. If we don't recognize it, we refuse to touch it further,
though I'm pretty sure this will frustrate users, I'm sure that it'll frustrate
them more if we let Jobseeker stomp all over their preexisting database because
the alternative I was considering would be to WIPE EVERYTHING before we started
using it.

For Scala SQL, I picked ANORM, since it's pretty simple and fairly close to the
JDBC. What I wasn't anticipating was Qwen was perfectly capable of jacking open
the source jar and writing itself an ANORM usage guide. Neat. I should keep this
stuck in the back of my mind the next time I ask an agent to use an obscure or
poorly-documented library. If in want of some documentation, ask the agent
to write it! -- Currently Qwen's guide is better than the official ANORM
documentation!

I did have to step in a couple times. Qwen didn't know where Coursier keeps
its cache and didn't know where to look. I had to find it.

Qwen also got stuck on some test failures that I had to finish up. But overall,
about 3 hours of work was saved.

## Multi-Pass Implementation Of A Complicated Process

So, Jobseeker sucks in job posts from online. Then it packs these disparate
dataforms into a standardized shape. Then it normalizes timestamps and
textual data. Next step is striping out duplicates without losing any possibly
extra detail from earlier copies.

First was implement two simple functions: a means to identify duplicates across
sources, and a means to merge duplicates into a superpost that contained the most
detail available to us. I don't think this is gonna work in the wild, BUT this
almost quadrupled the number of test cases I have, and I do make sure that each
test is meaningful (as in it demonstrates a principal in our continuously
sprawling documentation), so I can claim that it's well-tested.

Then we moved on to database operations. I'm starting to see the context tax on
larger asks. At first, a task wouldn't occupy more than 1/5 the max context
available to Qwen, but the database work takes up over 1/2 of it per task.

We'll probably need a more terse representation for our documentation before
long. The ongoing project LIVES on this stuff, so it's vital that we keep it in
some form.

Any way, we implemented the batch protocol for caching and duplication
detection. We got to the point where we need to make some implementation
decisions for the actual deduplication step in our process.

It's been going super-smooth with Qwen. I can't multiplex agents like you
could with Claude, but I'm getting used to the constant context resets. Had to
add a handoff document for this multistage work. When I'm ready to retire it,
I'll ask Qwen to move the implementation notes it's accumulating to a different,
more stable document.
