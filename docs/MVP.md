
# MVP Specification — scala-jobseeker

Status: **Draft / Planning**
Last updated: **2026-12-25**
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
| `docs/CACHE_SCHEMA.md` | SQLite cache schema, persistence-layer selection, `init()` verification; dedupe rules summarized, design of record in `docs/DEDUPLICATION.md` | Design complete for dedupe; persistence layer implemented (`DB` connection manager, `init()` verified per section 4.5) |
| `docs/DEDUPLICATION.md` | The dedupe design of record: `dedupe_key` rules, the date window, fullest-wins winner selection, the per-field merge, the batch protocol, the `Deduplicator` stage and its accounting | Implemented; `DeduplicatorSuite` covers the documented behaviors |
| `docs/normalization/Normalizer.md` | Normalizer rules: publish-date filtering, HTML stripping (JSoup), title-case normalization; purity contract | Implemented; documented behaviors covered by `NormalizerSuite` |
| `README.md` | Environment setup, Theater description, model selection | Current |
| `THOUGHTS_AND_NOTES.md` | Agentic workflow notes, ongoing discussion | Living |
| `AGENTS.md` | Agent agreement and project conventions | Living |
| `docs/apis/adzuna/swagger.json` | Adzuna API spec | Reference |
| `docs/apis/remotely/openapi.json` | Remotely API spec | Reference |
| `docs/apis/ollama/openapi.yaml` | Ollama API spec | Reference |
| `docs/OLLAMA.md` | Ollama integration design of record: `ollama` module layout, schema families, config, client behavior contract, test strategy | Design complete, not yet implemented |

---

## 1. Objective

**Status: In-Progress**

A local-first CLI that ingests job postings from multiple sources, scores them against a structured candidate profile using a local `tev1` model, and produces a ranked match report plus tailored cover letter and resume drafts.

### MVP includes

- Local-first, single-command run: `jobseeker run --config config/`
- Two source adapters for the first release: Adzuna and Remotely, both HTTP
  JSON APIs
- Deterministic filtering happens in the source adapters, before any LLM call;
  there is no separate hard-filter pipeline stage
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
- The periodic re-resolution pass for transitive chains and stale
  `detail_score` values (`docs/CACHE_SCHEMA.md` sections 6–7). Deferred
  until real runs show need; do not build speculatively

---

## 2. Architecture

**Status: In-Progress**

### Stage graph

```
[Fanout per configured SourceAdapter] SourceAdapter -> Raws -> Extracted -> Normalized
  -> Deduplicated -> Scored -> [Fanin] -> Report
```

The pipeline operates on `JobPosting`s throughout. The progress types
(`Raws`, `Extracted`, `Normalized`, `Deduplicated`, `Scored`, `Report`) are
defined in `jobseeker/src/core/PipelineWrappers.scala`; each marks the output
at the end of one stage and carries the postings plus any failures or metadata
the next stage needs. The normalize stage is implemented against these types:
`Normalizer.normalize(Extracted): Normalized` filters future-dated postings,
strips HTML, and title-cases, carrying extraction failures forward. The
deduplicate stage is implemented as `jobseeker.dedupe.Deduplicator`:
`deduplicate(Normalized): Future[Deduplicated]` writes the batch into the
SQLite cache, resolves the duplicate blocks it touches, and reads the outcome
back — survivors ride into `Deduplicated.postings`, drops are recorded as
`Duplicate`s, and the carried-forward accounting passes through untouched. See
`docs/DEDUPLICATION.md` for the design. Reporting runs in an aggregation step
over the fan-in and produces a single `Report` instance.

**Accounting principle.** Everything the pipeline takes out rides forward:
extraction failures, normalization rejections, and dedupe collisions travel
through the stage wrappers (`Normalized`, `Deduplicated`, `Scored`) into the
fan-in, so the `Report` can give an accounting of what didn't make it all the
way through, where things failed, and largely why. This matches the existing
convention that problems are collected rather than thrown.

There is a `theater` module that handles the graph processing. It is the only
deliberately separate module in the project; see section 3.

### Stage purity

The per-stage purity table that previously lived here has been removed. Working
out every stage's purity before those stages exist produced aspirations rather
than guidance.

What is settled comes from `jobseeker.core.SourceAdapter`:

- `fetch` is fully impure, wrapping the I/O action, and returns a `Future[Raws[FetchT]]`. It
  is allowed to throw; the processing streams are durable enough to handle it.
- `extract` must never throw. Extraction problems are intercepted and collected
  into a `Vector[ExtractFailure]` alongside the extracted postings, returned
  as an `Extracted`. `extract` takes a `Raws[FetchT]`, so the config tag rides
  along for source attribution. Failures reference the failed raw post by
  stable ID; `Raws` remains the source of truth for payloads.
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
| `jobseeker.persistence` | `DB`, the SQLite connection manager (`usingConnection`, `init()`, `close()`); connection handling only, no statements. `PostingCodec`: the `JobPosting` ⇄ row codec owning the token mapping and `detail_score`/`detail_bonus`, with `CachedPosting` carrying the cache-only fields |
| `jobseeker.normalization` | `Normalizer`: publish-date filtering, HTML stripping, title-case normalization. Stateless utility object; pure, no `DB` handle. Rules in `docs/normalization/Normalizer.md` |
| `jobseeker.dedupe` | `DedupeKey`: canonical `company \u001f title` key computation per `docs/CACHE_SCHEMA.md` section 5, `Merger`: the per-field merge of design 4.4, and `WindowComparison`: the pairwise date-window match of section 5 — all pure, depending on `core` and `persistence` only. `Resolver`: the DB-touching resolve pass of section 5's Scala half, with statements written per-user, plus `resolveBlockOn`, the connection-passing variant the batch's resolve step uses. `BatchWriter`: the batch writer driving section 5's SQL half — insert fast path, `posting_sources` upsert, flag-pending `UPDATE` — then resolving each touched block through `resolveBlockOn`, one transaction per batch |

Dependencies between packages are not enforced by the build, so they are a
code-review concern rather than a compile-time one. The intended dependency
edges are:

| Package | May depend on |
| --- | --- |
| `jobseeker.core` | — (the root; nothing depends on it depending on anything) |
| `jobseeker.source` | `core` |
| `jobseeker.persistence` | `core` |
| `jobseeker.normalization` | `core` |
| `jobseeker.dedupe` | `core`, `persistence` |
| `jobseeker.scoring`, `jobseeker.reports`, `jobseeker.drafts` (when implemented) | `core`, `persistence` |

`dedupe` depends on `persistence` because dedupe needs database access to
assess whether a posting has been seen before. Scoring, reporting, and drafts
follow the same shape once implemented. `jobseeker.core` remains the root:
nothing in it depends on any other package.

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
| `jobseeker.core.DedupeConfig` | `windowDays`, the dedupe stage's date-window size in days (default 3); see `docs/DEDUPLICATION.md` |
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

**`tev1` is the decision engine.** Section 8's scoring description — a
decision engine weighing matching criteria drawn from the `WorkProfile` —
refers to this contract, not a separate component. The interface to it is
not yet specified; that will be worked when the scorer is implemented, using
the Ollama OpenAPI JSON the user will provide.

No Ollama client exists yet, but the API spec is now present at
`docs/apis/ollama/openapi.yaml`, and the integration design of record is
`docs/OLLAMA.md`: a standalone `ollama` module covering the documented API
surface.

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

Hard filtering is handled by the source adapters, before any LLM call; there
is no separate hard-filter stage in the pipeline. Only ambiguous conditions
defers to tev1.

Scoring uses a decision engine to weigh matching criteria. Criteria are
elements of the user's `WorkProfile`, and scores are recorded as a `Double`
between 0 and 1. The decision engine **is `tev1`** (section 7): hosted by a
local Ollama, using the SystemOne API. The exact specification is undecided
until the scorer is implemented; the weights and thresholds above are
starting values, not a settled contract.

Ranking is part of the reporting fan-in and aggregation rather than its own
stage: ranking is not workable without a view of the rest of the collected
dataset, which only the aggregation step has.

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
| 2026-12-23 | Section 1b: added `docs/normalization/Normalizer.md` to the design document index |
| 2026-12-23 | Section 3: `jobseeker.normalization` recorded as a pure stateless utility object with no `DB` dependency; rules delegated to `docs/normalization/Normalizer.md` |
| 2026-12-23 | Noted that normalization implementation is on hold until the pipeline progress types (`ExtractedJob`, `NormalizedJobPosting`) exist; source adapters will be refactored onto them afterward |
| 2026-12-23 | Section 2: stage graph renamed onto the progress types in `jobseeker/src/core/PipelineWrappers.scala` (`Raws`, `Extracted`, `Normalized`, `Deduplicated`, `Scored`, `Report`); fixed the "SouceAdapter" typo; recorded that the pipeline operates on `JobPosting`s and reporting aggregates into a single `Report` |
| 2026-12-23 | Sections 1, 2, 8: dropped the `HardFilter`, `Tev1Score`, and `Rank` pipeline stages. Filtering is handled by the source adapters; ranking is part of the reporting fan-in/aggregation, which needs a view of the whole collected dataset. Scoring spec (decision engine, `Double` scores in 0–1, criteria drawn from `WorkProfile`) is left undecided until the scorer is implemented |
| 2026-12-23 | Sections 7–8: recorded that `tev1` *is* the decision engine — local Ollama, SystemOne API. The interface spec is deferred until the scorer is implemented, using the OpenAPI JSON the user will provide |
| 2026-12-23 | Section 2: `extract` now returns `Extracted` (postings plus top-level `ExtractFailure`s) instead of a tuple; `ExtractFailure` moved out of `SourceAdapter` into `PipelineWrappers.scala`, referencing failed raws by stable ID only — `Raws` remains the payload source of truth. Adapters and their suites updated to match |
| 2026-12-23 | Section 2: `fetch` now returns `Future[Raws[FetchT]]`, carrying the config tag alongside the payload so each fetched batch is traceable to the configuration that produced it. Adapters wrap their results at the pipeline boundary; both adapter suites assert on the wrapper |
| 2026-12-23 | Section 2: `extract` now takes a `Raws[FetchT]`, so the config tag flows through extraction for source attribution; the fetch-then-extract handoff is fully typed (`Raws -> Extracted`) |
| 2026-12-23 | Section 2: `Normalized.rejected` now carries `Rejected` pairs (posting plus reason), linking each rejected posting to why it left the pipeline; the `Normalizer` stub is a pure object with `normalize(Extracted): Normalized`. Implementation still on hold pending the stage wiring |
| 2026-12-23 | Section 2: recorded the accounting principle — extraction failures, normalization rejections, and dedupe collisions ride forward through the stage wrappers into the fan-in, so the `Report` accounts for what didn't make it through. `Normalized` gains carried-forward `failures`; `Deduplicated` gains `failures` and `rejected`; `Scored` gains all three error vectors |
| 2026-12-23 | `Normalizer.normalize` implemented per `docs/normalization/Normalizer.md`: publish-date filter (future dates rejected as `Rejected` pairs), JSoup HTML stripping (empty `Safelist`) on title/company name/description with `rawText` untouched, book-title casing with whitespace collapsing. `NormalizerSuite` covers the documented behaviors; sections 1b and 2 updated to reflect the implementation |
| 2026-12-23 | Section 1b: `CACHE_SCHEMA.md` status updated to "design complete for dedupe" — its batch protocol was reworked against decisions 4.1, 4.3, and 4.4, closing all four recorded staleness items |
| 2026-12-23 | Section 1b: `CACHE_SCHEMA.md` status corrected — the persistence layer is implemented, not partially stubbed; `DB.init()` carries the full section 4.5 verification, covered by `DBSuite` |
| 2026-12-23 | Section 3: `jobseeker.dedupe` package recorded; `DedupeKey` implemented per `docs/CACHE_SCHEMA.md` section 5 with `DedupeKeySuite` covering the documented behaviors |
| 2026-12-23 | Section 3: `jobseeker.persistence` extended with `PostingCodec`, the row codec per `docs/CACHE_SCHEMA.md` sections 2–3, with `CachedPosting` for the resolve pass and `PostingCodecSuite` covering the mapping and schema round-trips |
| 2026-12-23 | Section 3: intended package dependency edges recorded — `dedupe` may depend on `core` and `persistence` (dedupe needs DB access to detect seen postings); `scoring`, `reports`, and `drafts` will follow the same shape when implemented |
| 2026-12-23 | `DB.init()` implemented per `docs/CACHE_SCHEMA.md` section 4.5; section 1b status corrected from "partially stubbed" to implemented, covered by `DBSuite` |
| 2026-12-23 | Section 3: `jobseeker.dedupe.Merger` implemented per `docs/CACHE_SCHEMA.md` design 4.4 — the per-field merge with the enum orderings recorded in section 4.4; `MergerSuite` covers the documented behaviors |
| 2026-12-23 | Section 3: `jobseeker.dedupe.WindowComparison` implemented per `docs/CACHE_SCHEMA.md` section 5 — the pairwise date-window match in Scala (`ABS(a - b) <= window` for dated pairs, unconditional for a null side per 4.3), `window` a per-run parameter; `WindowComparisonSuite` covers the documented behaviors |
| 2026-12-23 | Section 3: `jobseeker.dedupe.Resolver` implemented per `docs/CACHE_SCHEMA.md` section 5's Scala half — the first DB-touching object, statements written per-user inside `DB.usingConnection`; `ResolverSuite` covers the documented behaviors against isolated in-memory databases |
| 2026-12-23 | Section 3: `jobseeker.dedupe.BatchWriter` implemented per `docs/CACHE_SCHEMA.md` section 5's SQL half — insert fast path, `posting_sources` upsert, flag-pending `UPDATE`, then `Resolver.resolveBlockOn` per touched block, one transaction per batch; `Resolver` gained `resolveBlockOn` as the connection-passing variant. `BatchWriterSuite` covers the documented behaviors against isolated in-memory databases |
| 2026-12-23 | Section 1b: `HANDOFF_DEDUPE.md` marked retired — the dedupe handoff is complete; Section 1: the periodic re-resolution pass recorded in the deferred list, so the deferred work outlives the handoff |
| 2026-12-23 | Section 1b: `HANDOFF_DEDUPE.md` replaced with a fresh briefing for the `Normalized -> Deduplicated` pipeline stage — cache pieces status, the stage's composition plan, open design questions, and durable facts |
| 2026-12-25 | `Deduplicator` implemented: the `Normalized -> Deduplicated` stage writes the batch through `BatchWriter`, then reads the outcome back from the cache — `superseded` rows become `Duplicate` drops (dropped posting + winner `posting_id` + `dedupe_key`), seen-before postings are silently absorbed, and the carried-forward accounting rides through. `DeduplicatorSuite` covers the documented behaviors against isolated in-memory databases |
| 2026-12-25 | Sections 2, 3, 4: the deduplicate stage recorded — `Deduplicator`/`DedupeConfig` in the package and configuration tables; `Deduplicated.duplicates` and `Scored.duplicates` carry the structured `Duplicate` type |
| 2026-12-25 | Section 1b: `docs/DEDUPLICATION.md` created as the consolidated dedupe design of record; `docs/HANDOFF_DEDUPE.md` deleted, its settled decisions and durable facts absorbed into the new document |
| 2026-12-26 | `docs/OLLAMA.md` created as the Ollama integration design of record; section 1b indexed the Ollama spec and the new design document; the "no Ollama spec exists" notes in sections 1b and 7 removed |
