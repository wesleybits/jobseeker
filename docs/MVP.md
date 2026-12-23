
# MVP Specification — scala-jobseeker

Status: **Draft / Planning**
Last updated: **2026-12-23**
Owner: wesle

This is the high-level specification, and doubles as the index for the
lower-level design documents listed in section 1b. Each section carries a
progress marker so a reader can tell intent from implementation:

- **Pending** — not started
- **In-Progress** — partially implemented
- **Completed** — implemented as described here

Design documents in this project are guidelines, not strict standards. Things
get discovered during implementation that the design didn't account for — the
SQLite cache over a run-directory tree being the current example — and the
documents get updated to match what was learned.

---

## 1b. Design document index

| Document | Subject | Status |
|---|---|---|
| `docs/CACHE_SCHEMA.md` | SQLite cache schema, persistence-layer selection, dedupe rules, `init()` verification | Design complete; persistence layer partially stubbed (`DB` connection manager, `init()` stubbed) |
| `README.md` | Environment setup, Theater description, model selection | Current |
| `THOUGHTS_AND_NOTES.md` | Agentic workflow notes, ongoing discussion | Living |
| `AGENTS.md` | Agent agreement and project conventions | Living |
| `docs/apis/adzuna/swagger.json` | Adzuna API spec | Reference |
| `docs/apis/remotely/openapi.json` | Remotely API spec | Reference |

An Ollama API spec is not yet present under `docs/apis/`. Whether Ollama
publishes one upstream is unverified; if it does not, one will need to be
authored. See section 7.

---

## 1. Objective

**Status: In-Progress**

A local-first CLI that ingests job postings from multiple sources, scores them against a structured candidate profile using a local `tev1` model, and produces a ranked match report plus tailored cover letter and resume drafts.

### MVP includes

- Local-first, single-command run: `jobseeker run --config config/`
- Two source adapters for the first release: Adzuna and Remotely, both HTTP
  JSON APIs
- Deterministic hard filtering before any LLM call
- `tev1` scoring via `/v1/systemone`
- Markdown output for all reports and drafts
- Durable state in a SQLite cache (`docs/CACHE_SCHEMA.md`), replacing the
  planned run-directory tree

### MVP excludes (deferred)

- Email and RSS source adapters. Both may require LLM involvement to extract
  specifics from HTML and natural-language data; they are held off since the
  Adzuna and Remotely APIs are enough for a first release, and will only be
  added if explicitly requested
- Live IMAP ingestion
- ODF/DOCX/PDF rendering
- Application status tracking across runs
- Vector search / embedding-based retrieval
- Web UI
- PDF/DOCX resume ingestion into master profile

---

## 2. Architecture

**Status: In-Progress**

### Stage graph

```
[Fanout per configured SouceAdapter] SourceAdapter -> RawPayload -> ExtractedJob -> NormalizedJobPosting
  -> Dedupe -> HardFilter -> [Fanin] -> Tev1Score -> Rank -> Report / Drafts
```

There is a `theater` module that handles the graph processing. It is the only
deliberately separate module in the project; see section 3.

### Stage purity

The per-stage purity table that previously lived here has been removed. Working
out every stage's purity before those stages exist produced aspirations rather
than guidance.

What is settled comes from `jobseeker.core.SourceAdapter`:

- `fetch` is fully impure, wrapping the I/O action, and returns a `Future`. It
  is allowed to throw; the processing streams are durable enough to handle it.
- `extract` must never throw. Extraction problems are intercepted and collected
  into a `Vector[ExtractFailure]` alongside the extracted postings.
- `makeRawBytes` must not throw, and must be stable and reversible — an
  identical `PostT` can be parsed back from the bytes it produced.
- `nlpExtractor` is the optional LLM path, used where deterministic processing
  is inadequate. Its default returns the deterministic result unchanged.

Remaining stages will be assessed as they are implemented rather than predicted
here.

---

## 3. Module layout

**Status: Completed**

The application is a unified application, not a multipart application stack.
There is no need to split it into modules yet, and keeping it unified avoids
dependency collisions later. The only side-artifact worth splitting out is
`theater`, so it is kept in its own module.

`build.mill` declares exactly two modules:

| Module | Depends on | Responsibility |
| --- | --- | --- |
| `jobseeker` | `theater` | The whole application |
| `theater` | — | Actor and graph processing library |

Packages inside the `jobseeker` module are directories, not modules, and carry
no dependency edges of their own:

| Package | Responsibility |
| --- | --- |
| `jobseeker.core` | Canonical domain types, `SourceAdapter` and `SourceAdapterConfig`, `CacheConfig`, per-source client and config objects under `core.adzuna` and `core.remotely` |
| `jobseeker.source` | `SourceAdapter` implementations: `Adzuna`, `Remotely` |
| `jobseeker.persistence` | `DB`, the SQLite connection manager (`usingConnection`, `init()`, `close()`); connection handling only, no statements |
| `jobseeker.normalization` | `Normalizer`: publish-date filtering, HTML stripping, title-case normalization |

Dependencies between packages are not enforced by the build, so they are a
code-review concern rather than a compile-time one. `jobseeker.core` is still
the intended root: nothing in it depends on `jobseeker.source`,
`jobseeker.persistence`, or `jobseeker.normalization`.

Scoring, generation, reporting, and CLI packaging will arrive as packages when
they are implemented, and will be split into modules only if there is a reason
to.

---

## 4. Configuration

**Status: In-Progress**

Configuration was originally specified as a HOCON `jobseeker.conf` plus a
`<profile>.json`. That has been replaced. Neither file exists, and no config
loader was written.

Configuration is now typed Scala case classes, decoded from whatever the CLI
ends up accepting:

| Type | Role |
| --- | --- |
| `jobseeker.core.SourceAdapterConfig[Query]` | Root trait. Carries `tag` and `query` |
| `jobseeker.core.adzuna.Config` | `appKey`, `appId`, `country`, `query`, `rootUrl` |
| `jobseeker.core.adzuna.QueryConfig` | Search parameters, snake-cased to match the API's query fields |
| `jobseeker.core.remotely.Config` | `tag`, `query`, `rootUrl` |
| `jobseeker.core.remotely.QueryConfig` | Client-side refinement filters, since the listings endpoint supports only pagination |
| `jobseeker.core.CacheConfig` | `databaseFile`, exposing `jdbcUrl` |
| `jobseeker.core.WorkProfile` | Worker profile: contact details, `workHistory`, `sideProjects`, `education`, `willingToMove` |

`tag` on every `SourceAdapterConfig` exists so a `JobPosting` can be traced
back to the configuration that produced it, which is what lets multiple
instances of one source be tuned independently.

Still open: the config file format, the loader, and the scoring and Ollama
configuration objects. These will be settled alongside the stages that consume
them.

---

## 6. Concepts requiring representation

**Status: In-Progress**

This section describes the concepts the application needs to represent, not the
type tree that represents them. Type trees are left unspecified here until
after they are implemented; the definitions live in `jobseeker/src/core`.

### Ingested posting

The core concept. A posting needs to carry everything required to consider it
for an open position, trace it to its source, detect duplication, and draft
application artifacts from it.

Concepts it composes:

- **Attendance** — on-site, hybrid, or remote
- **Compensation** — unlisted, hourly, a strict salary, or a salary range
- **Employment type** — full-time or contract, the latter carrying a term
  duration and its units
- **Location** — either online-only, or a city within a federal jurisdiction
  and country
- **Hiring company** — name, business, website, country. Company has no
  identity key yet, which is why the cache inlines it rather than normalizing
  it; see `docs/CACHE_SCHEMA.md` principle 4
- **Source attribution** — which source and which configuration produced it
- **Raw text and stable ID** — the unparsed content, for debugging extraction,
  and a hash of it for fast duplicate filtering
- **Publication date** — optional; the date the post appeared

### Worker profile

The candidate side. Contact details, current location, work history, side
projects, education, and locations the worker is willing to move to. Work
history entries carry projects, which split into public projects (repository
URL, description, tech) and private projects (terse description and tech only,
since their internals may be under NDA).

Education carries an institution type and location, attendance dates, and a
degree whose shape depends on its level — a vocational degree names a
vocation, an associates names a major, higher degrees name a college and major.

Dates are month/year rather than full dates, since neither work history nor
education is known to day precision.

### Scoring and routing

Not yet defined. Scoring needs a verdict concept, a per-criterion scorecard, and
a disposition that can pass, fail with a reason, or defer with a reason. See
sections 7 and 8.

### Invariants carried forward

- A posting's body is never empty. An empty body is a parse failure, not a low
  score.
- Compensation is absent when unknown, never present with all-zero bounds.
- `makeRawBytes` is stable and reversible. An identical posting can be parsed
  back from the bytes it produced.
- `extract` never throws. Problems are collected as extraction failures.

### Not yet represented

Everything scoring-, generation-, and reporting-related. These will be added as
they are implemented, rather than specified ahead of time.

---

## 7. tev1 contract

**Status: Pending — aspirational**

Nothing in this section is implemented. There is no Ollama client under
`jobseeker/src`. It is recorded here as the intended contract, to be worked
after the normalizer.

No Ollama client exists yet, so no request or response codec has been written.
`docs/apis/` currently holds specs for Adzuna and Remotely only. Whether Ollama
publishes an OpenAPI document upstream is unverified; if it does not, one will
need to be authored.

Endpoint: `/v1/systemone`

### Request

Top-level keys: `model`, `state`, `questions`.

| Question type | `criteria` shape | Response field |
| --- | --- | --- |
| `choice` | object: option key -> description | `choice` (string) + `confidence` (map) |
| `noul` | absent | `noul` (float 0.0–1.0) |
| `score` | array: ordered scale | unverified; confirm against a spec when one exists |

Note the asymmetry: `criteria` is an **object** for `choice` and an **array** for `score`. Encode this in the codec and cover it with a round-trip fixture test.

### Answer interpretation

- `noul` is a boolean **probability**, not a boolean. Threshold into yes/no/maybe.
- Raw tev1 output is never the final score. Answers are mapped to weighted criteria first, then aggregated and normalized.

### Model selection

**Nanbeige 4.3 was selected for data extraction and draft generation tasks.**
It is a small 3B-parameter model with surprisingly high accuracy and good work
speed, which matters because the project runs entirely on local, resource
constrained hardware rather than a paid subscription.

`tev1` remains the target for scoring. Different models can be configured, so
the choice is not baked into the client.

---

## 8. Scoring and routing

**Status: Pending — aspirational**

Nothing in this section is implemented. The weights and thresholds below are
starting values to be tuned against real runs, not decisions that have been
validated.

Initial weights (tunable):

| Criterion | Weight |
| --- | --- |
| Role fit | 0.30 |
| Skill overlap | 0.25 |
| Location fit | 0.20 |
| Seniority fit | 0.15 |
| Industry fit | 0.10 |

Initial thresholds (tunable):

| Overall score | Route |
| --- | --- |
| `< 0.35` | reject |
| `0.35–0.60` | review |
| `> 0.60` | accept |

Hard filters run before tev1 and short-circuit on the first `Fail`. Only ambiguous conditions defer to tev1.

Note that dedupe is no longer specified here. It is specified in
`docs/CACHE_SCHEMA.md` section 5, which supersedes the earlier
source-posting-id-then-URL-then-company-title-location rule.

---

## 9. Changelog

| Date | Change |
|---|---|
| 2026-12-11 | Initial specification drafted from design discussion |
| 2026-12-22 | Removed the task checklist, decisions log, acceptance criteria, open questions, and changelog sections; the task list was not being maintained and the project is now past normalization |
| 2026-12-22 | Reframed this document as the high-level specification and index for lower-level design documents, with Pending / In-Progress / Completed markers per section |
| 2026-12-22 | Added the design document index as section 1b |
| 2026-12-22 | Section 1: corrected the adapter list to Adzuna and Remotely; moved Email and RSS to deferred with the reason recorded; replaced "no database, no durable state" with the SQLite cache |
| 2026-12-22 | Section 2: removed the speculative side-effect table and the progressive state class paragraph; replaced with the purity contract documented in `SourceAdapter` |
| 2026-12-22 | Section 3: replaced the hypothetical eight-module layout with the actual two-module build and three packages, recording the unified-application decision |
| 2026-12-22 | Section 4: replaced the HOCON `jobseeker.conf` and `<profile>.json` design with the typed configuration case classes that exist |
| 2026-12-22 | Section 5: removed the run directory layout; superseded by the SQLite cache |
| 2026-12-22 | Section 6: restructured from a canonical type table into concepts requiring representation, leaving the type tree unspecified until implemented |
| 2026-12-22 | Sections 7 and 8: marked aspirational |
| 2026-12-22 | Recorded the decision that Nanbeige 4.3 was selected for extraction and draft generation |
| 2026-12-22 | Noted that no Ollama API spec exists under `docs/apis/`, and that upstream publication is unverified |
| 2026-12-23 | Section 3: `jobseeker.caching` package removed; `jobseeker.persistence` (`DB` connection manager) and `jobseeker.normalization` (`Normalizer`) recorded in the package table |
| 2026-12-23 | Section 4: corrected `CacheConfig` to expose `jdbcUrl`, matching the code |
| 2026-12-23 | Section 1b: `CACHE_SCHEMA.md` status updated — persistence layer partially stubbed rather than unstubbed |
