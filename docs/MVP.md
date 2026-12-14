
# MVP Specification — scala-jobseeker

Status: **Draft / Planning**
Last updated: **2026-12-11**
Owner: wesle

This is a live document. Update the checklist, decisions log, and changelog after every work session.

---

## 1. Objective

A local-first CLI that ingests job postings from multiple sources, scores them against a structured candidate profile using a local `tev1` model, and produces a ranked match report plus tailored cover letter and resume drafts.

### MVP includes

- Local-first, single-command run: `jobseeker run --config config/`
- Three source adapters: local file, HTTP JSON, HTTP HTML
- Deterministic hard filtering before any LLM call
- `tev1` scoring via `/v1/systemone`
- Markdown output for all reports and drafts
- Filesystem artifacts per run (no database, no durable state)

### MVP excludes (deferred)

- Live IMAP ingestion (spooled `.eml` directory only)
- Database access (JDBC deferred; see Decisions Log)
- ODF/DOCX/PDF rendering
- Application status tracking across runs
- Vector search / embedding-based retrieval
- Web UI
- PDF/DOCX resume ingestion into master profile

---

## 2. Architecture

### Stage graph

```
[Fanout per configured SouceAdapter] SourceAdapter -> RawPayload -> ExtractedJob -> NormalizedJobPosting
  -> Dedupe -> HardFilter -> [Fanin] -> Tev1Score -> Rank -> Report / Drafts
```

There is a `theater` module that should be able to handle the graph processing.

### Side-effect policy

| Stage | Pure? | Notes |
|---|---|---|
| Fetch | Impure | Network / file reads; outputs batches; non-blocking |
| Extract | Pure | Total functions; fixtures under test -- may need to be specialized for specific SourceAdapters to handle divergent schemas |
| Normalize | Pure | |
| Dedupe | Pure | Requires total ordering; use sorted fold |
| HardFilter | Pure | |
| Score | Impure | Bounded Ollama call pool |
| Rank | Pure | |
| Generate | Impure | Bounded Ollama call pool |
| Report | Impure | File writes only |

For handling collections of posts at a time, we will use a system of progressive state classes. Each possess a `next` method that produces a state class instance of the next stage of the process. This allows for each state to accept and emit the appropriate state types. Since they share no superclasses, this reduces the chances of missed expected updates at each stage. Following is only an example of what I mean, real implementation will be different.

---

## 3. Module layout

| Module | Depends on | Responsibility |
|---|---|---|
| `jobseeker.core` | — | Canonical domain types only |
| `jobseeker.config` | core | YAML loading + validation |
| `jobseeker.sources` | core | Source adapters |
| `jobseeker.extraction` | core, config | Raw payload -> canonical posting |
| `jobseeker.scoring` | core, config | tev1 client, question set, aggregation |
| `jobseeker.generation` | core, config, scoring | Cover letter + resume drafts |
| `jobseeker.report` | core, config | Markdown report rendering |
| `jobseeker.cli` | all | Main entry, wiring |

Dependency rule: all arrows point at `core`. `core` depends on nothing. No cycles permitted.

---

## 4. Configuration

There are two configuration files. A big-config (`jobseeker.conf`) that configures less dynamic parameters, such as sources, `tev11` scoring questions, output, LLM models and roles, output locations, credentials, and app IDs. The other (`<profile>.json`) contains the target's resume and work history.


### `jobseeker.conf`

A HOCON file, not YAML. Hocon is the majorly supported format for Scala and Java programs, and designed specifically for human consumption manipulation. A default `jobseeker.conf` will be generated if none is found, and the user will be encouraged to look it over and edit it to taste. Hocon supports comments, so the default should contain enough documentation so a person can go in blind an produce a working configuration without needing to look anything up.

It will contain the following root keys: 
- `sources`: a map of source configurations, keyed by source name, with values being configuration objects appropriate for it's type. For APIs, this will be root URLs, authentication keys (if any), and query parameters. For databases, this would be credentials, host, port, database, and schema name. Other kinds of source adapters will receive their own configuration schemas here. 
- `socring`: we'll be targeting `tev1` for scoring purposes. This object will be used to fine-tune scoring thresholds and configure custom questions to ask. 
- `ollama`: Ollama will be the expected hosting environment for the user's LLMs. There will be three mandatory sub keys that require configuration objects:
  - `scoring`: The will be for configuring a typesafe decision engine like `tev1`. 

### `<profile>.json`

---

## 5. Run directory layout

Each invocation produces an isolated run directory.

```
runs/<timestamp>/
  raw/<sourceId>/<contentHash>.<ext>
  parsed/<postingId>.json
  rejected/<postingId>.json
  scored/<postingId>.json
  errors/<stage>-<contentHash>.json
  report/matches.md
  report/review.md
  report/rejected.md
  report/run-summary.md
  drafts/<postingId>/
    post.json
    cover-letter.md
    resume.md
  run-summary.json
```

Every fetched posting must be written to disk. Nothing is silently dropped.

---

## 6. Canonical types (specification)

| Type | Notes |
|---|---|
| `PostingId` | Opaque; derived from source id + normalized company/title/location |
| `SourceId` | Opaque; from `sources.yaml` |
| `RawPayload` | Immutable original bytes/text; never mutated |
| `JobPosting` | Canonical, source-independent |
| `Company` | name, kind, size, url |
| `Role` | title, family set, seniority |
| `Location` | Remote / Hybrid / OnSite / Unknown |
| `CompRange` | min, max, currency, period, equity; `None` when unknown (never zeroed) |
| `JobBody` | headline, requirements, niceToHave, responsibilities, benefits, other |
| `Verdict` | Accept / Reject / Review |
| `Scorecard` | overall, criteria vector, schema hash, model id |
| `Disposition` | Pass / Fail(reason) / Defer(reason) |

Invariants enforced at the boundary:

- `JobBody` is never empty; an empty body is a parse failure, not a low score.
- `CompRange` is `None` when unknown, never `Some` with all-`None` bounds.

---

## 7. tev1 contract

Endpoint: `/v1/systemone`

### Request

Top-level keys: `model`, `state`, `questions`.

| Question type | `criteria` shape | Response field |
|---|---|---|
| `choice` | object: option key -> description | `choice` (string) + `confidence` (map) |
| `noul` | absent | `noul` (float 0.0–1.0) |
| `score` | array: ordered scale | unverified; confirm against Swagger |

Note the asymmetry: `criteria` is an **object** for `choice` and an **array** for `score`. Encode this in the codec and cover it with a round-trip fixture test.

### Answer interpretation

- `noul` is a boolean **probability**, not a boolean. Threshold into yes/no/maybe.
- Raw tev1 output is never the final score. Answers are mapped to weighted criteria first, then aggregated and normalized.

---

## 8. Scoring and routing

Initial weights (tunable in `scoring.conf`):

| Criterion | Weight |
|---|---|
| Role fit | 0.30 |
| Skill overlap | 0.25 |
| Location fit | 0.20 |
| Seniority fit | 0.15 |
| Industry fit | 0.10 |

Initial thresholds (tunable):

| Overall score | Route |
|---|---|
| `< 0.35` | reject |
| `0.35–0.60` | review |
| `> 0.60` | accept |

Hard filters run before tev1 and short-circuit on the first `Fail`. Only ambiguous conditions defer to tev1.

---

## 9. Task checklist

Task IDs are stable. Update the checkbox and the Changelog when one is completed.

### Phase 0 — Repository bootstrap

- [ ] T-01 `mill` wrapper committed and `mill resolve _` runs clean
- [ ] T-02 `.scalafmt.conf` and `.scalafix.conf` committed
- [ ] T-03 `.gitignore` covers `runs/`, `target/`, `.bsp/`, `config/*.local.yaml`
- [ ] T-04 Eight Mill modules created with dependency edges matching section 3
- [ ] T-05 CI config builds and tests on Windows

### Phase 1 — Core domain

- [ ] T-10 Define `JobPosting`, `Company`, `Role`, `Location`, `CompRange`, `JobBody`
- [ ] T-11 Define `PostingId` as opaque type with derived constructor
- [ ] T-12 Define `Verdict`, `Disposition`, `RejectReason`, `DeferReason`
- [ ] T-13 Define `Profile`, `WeightedSkill`, `Dealbreaker`, `CompFloor`
- [ ] T-14 Define `RawPayload`, `SourceDescriptor`, `Cursor`, `PollResult`
- [ ] T-15 Define `Scorecard`, `CriterionScore`
- [ ] T-16 Core module compiles with zero external dependencies

### Phase 2 — Configuration

- [ ] T-20 Choose YAML library and record decision
- [ ] T-21 `profile.yaml` schema + decoder
- [ ] T-22 `sources.yaml` schema + decoder
- [ ] T-23 `scoring.yaml` schema + decoder
- [ ] T-24 `extraction.yaml` schema + decoder
- [ ] T-25 `output.yaml` schema + decoder
- [ ] T-26 Startup validation: weights sum, empty profile, unknown adapter id, writable output
- [ ] T-27 Example config directory committed under `example-config/`

### Phase 3 — Ingestion

- [ ] T-30 Define `Source` and `SourceSession` interfaces
- [ ] T-31 Manual `SourceRegistry` with `register` / `get`
- [ ] T-32 Local file adapter (`.json`, `.html`, `.txt`, `.eml`)
- [ ] T-33 HTTP JSON adapter with configurable request headers
- [ ] T-34 HTTP HTML adapter
- [ ] T-35 Raw payload content hashing and write-through to `raw/`
- [ ] T-36 Per-source limits and `--limit` flag honored

### Phase 4 — Extraction and normalization

- [ ] T-40 Build fixture directory: 1 JSON API, 1 HTML scrape, 1 plain text, 1 `.eml`
- [ ] T-41 JSON extractor + source-specific mapper
- [ ] T-42 HTML extractor: boilerplate selector list, main-content scoring
- [ ] T-43 Block segmentation preserving heading/bullet structure
- [ ] T-44 Section classification via external lexicon resource file
- [ ] T-45 Plain-text extractor
- [ ] T-46 Minimal `.eml` body extraction (defer full MIME handling)
- [ ] T-47 Normalization: company name, title, location, employment type, comp range
- [ ] T-48 Dedupe by source posting id, then normalized URL, then company+title+location
- [ ] T-49 `parserVersion` recorded in `Provenance`; version = hash of selectors + lexicon
- [ ] T-50 Fixture tests pass for all four content types

### Phase 5 — Hard filtering

- [ ] T-55 `Constraint` trait and `FilterChain` with short-circuit on `Fail`
- [ ] T-56 Employment type constraint
- [ ] T-57 Location constraint
- [ ] T-58 Company blacklist constraint
- [ ] T-59 Industry constraint
- [ ] T-60 Comp floor constraint with currency normalization
- [ ] T-61 Custom dealbreaker constraints
- [ ] T-62 Every rejection artifact includes machine-readable reason

### Phase 6 — tev1 scoring

- [ ] T-65 Request builder from `Question` definitions
- [ ] T-66 Response codec covering `choice`, `noul`, and `score`
- [ ] T-67 Round-trip fixture test using the known example payload
- [ ] T-68 `Judge` trait plus `FakeJudge` for tests
- [ ] T-69 Real Ollama client against `/v1/systemone`
- [ ] T-70 Bounded concurrency pool for Ollama calls (default 1–4)
- [ ] T-71 `state` string renderer with discriminative facts first
- [ ] T-72 Answer -> weighted criterion mapping
- [ ] T-73 Score aggregation and normalization
- [ ] T-74 Cache key = hash(model + schema hash + state hash); skip repeat calls

### Phase 7 — Reporting

- [ ] T-80 `matches.md` ranked table with per-row explanation
- [ ] T-81 `review.md` grouped by `DeferReason`
- [ ] T-82 `rejected.md` with reason-frequency table
- [ ] T-83 `run-summary.md` and `run-summary.json` with stage counts
- [ ] T-84 Reason-frequency table reflects hard-filter reject counts

### Phase 8 — Draft generation

- [ ] T-90 Bullet/project selection by relevance to posting requirements
- [ ] T-91 Deterministic cover letter template from selected evidence
- [ ] T-92 Deterministic tailored resume assembly
- [ ] T-93 Optional small-model refinement behind a config flag
- [ ] T-94 Generator may rewrite supplied evidence; may not invent experience
- [ ] T-95 Drafts written to `drafts/<postingId>/`

### Phase 9 — CLI packaging

- [ ] T-100 `jobseeker run --config <dir>` entry point
- [ ] T-101 Flags: `--run-dir`, `--dry-run`, `--limit`, `--verbose`
- [ ] T-102 Stage-level subcommands (`fetch`, `parse`, `score`, `report`) stubbed
- [ ] T-103 Graceful per-posting failure isolation
- [ ] T-104 `mill jobseeker-cli.assemblyJar` produces a runnable artifact
- [ ] T-105 Launch script or packaged binary verified on Windows PowerShell

### Phase 10 — First real run and tuning

- [ ] T-110 Two real sources configured (one JSON API, one HTML)
- [ ] T-111 Record extraction quality observations
- [ ] T-112 Record false-reject rate and adjust filters
- [ ] T-113 Record score explanation usefulness and adjust weights
- [ ] T-114 Confirm re-run with unchanged input produces equivalent output
- [ ] T-115 Review MVP acceptance criteria in section 11

---

## 10. Decisions log

| ID | Date | Decision | Rationale |
|---|---|---|---|
| D-001 | 2026-12-11 | Actors only at I/O boundary; deterministic stages are plain folds | Removes termination and ordering problems from the core |
| D-002 | 2026-12-11 | Markdown is canonical; ODF/DOCX/PDF rendered later via Pandoc | Avoids hand-rolling OODF zip structure |
| D-003 | 2026-12-11 | Master resume is structured data, not a template | Makes tailoring a data operation |
| D-004 | 2026-12-11 | `Profile` and tev1 question set are derived from the same source | Tuning becomes a config change |
| D-005 | 2026-12-11 | Stateless MVP; run directories are the only persistence | Defers schema design without blocking later state |
| D-006 | 2026-12-11 | Start with file source, then HTTP JSON, then HTTP HTML | Removes network uncertainty while designing extraction |
| D-007 | 2026-12-11 | JDBC deferred entirely from MVP | Recruiter integration not confirmed |

---

## 11. Acceptance criteria

The MVP is complete when all of the following hold:

- [ ] `jobseeker run --config config/` completes without manual intervention
- [ ] Ingests at least one local file source and one network source
- [ ] Every fetched posting is written to `raw/`
- [ ] Every parsed posting has a stable `PostingId`
- [ ] Hard-filter rejects include a machine-readable reason
- [ ] tev1 scores are decoded, weighted, and summarized
- [ ] Report output contains accepted, review, and rejected sections
- [ ] Accepted and review postings have Markdown cover letter and resume drafts
- [ ] Re-running with unchanged input produces equivalent output
- [ ] No database or live IMAP is required

---

## 12. Open questions

| ID | Question | Status |
|---|---|---|
| Q-001 | `score` type response envelope shape — confirm against Ollama Swagger | Open |
| Q-002 | tev1 max context window; determines `state` string truncation policy | Open |
| Q-003 | Does `noul` permit a null/unavailable state distinct from 0.0? | Open |
| Q-004 | First JSON API source to target (Greenhouse? Lever? Ashby?) | Open |
| Q-005 | Whether the recruiter integration is confirmed and which engine | Open |
| Q-006 | YAML library selection | Open |
| Q-007 | JSON library selection (circe? zio-json? upickle?) | Open |
| Q-008 | HTML-to-text library selection (jsoup assumed) | Open |

---

## 13. Changelog

| Date | Change |
|---|---|
| 2026-12-11 | Initial specification drafted from design discussion |
````

Two commands to get this on disk in Neovim:

```powershell
New-Item -ItemType Directory -Path C:\Users\wesle\Projects\scala-jobseeker -Force
```
