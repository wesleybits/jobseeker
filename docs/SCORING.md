# Design of record: the scoring unit

Status: **Design complete; implementation following**
Last updated: **2026-12-26**
Owner: wesle

This is the design for the pipeline's `Deduplicated -> Scored` stage. The
scorer scores **job postings only**: it matches each posting against the
worker's `WorkProfile` and records the outcome as a Scorecard. Judgment —
routing a posting to accept / review / reject, and anything about the worker's
goals — is applied later, by the reporting fan-in. The scorer never rejects;
every posting it is given comes out scored.

The weights and thresholds in `docs/MVP.md` section 8 are starting values,
not settled contract; they live in `ScoringConfig` and are tunable per run.

## 1. The pieces

| Piece | Package | Impurity | Responsibility |
| --- | --- | --- | --- |
| `Scorecard`, `Criterion`, `ScoringConfig`, `ScoringError` | `jobseeker.core` | pure | The data: per-criterion scores with justifications, weights and thresholds, and the scoring-stage error type |
| `OllamaClient` | `jobseeker.core.ollama` | impure | HTTP client for Ollama's `/v1/systemone` endpoint, per `docs/apis/ollama/openapi.yaml` |
| `BaselineScorer` | `jobseeker.scoring` | pure | Deterministic scoring: skill overlap and location fit, computed directly from the profile and posting |
| `LlmScorer` | `jobseeker.scoring` | impure | Scoring through tev1 via `OllamaClient` |

`jobseeker.scoring` depends on `core` only — the baseline scorer needs no DB
handle, and the LLM scorer's transport lives behind `OllamaClient` in `core`,
so the scoring package keeps its dependency edge narrow.

## 2. Scorecard

A `Scorecard` stores the scoring outcome for one posting:

- **`criteria: Vector[Criterion]`** — one per scored criterion, in a fixed
  order: skill overlap first, then location fit. Each criterion carries:
  - `name` — `Criterion.SkillOverlap` / `Criterion.LocationFit`
  - `score: Double` — clamped to 0.0–1.0 by construction; a criterion score
    is always produced, never absent
  - `justification: String` — a plain-language explanation of why the score is
    what it is, produced by whichever scorer filled the criterion in
- **`weights`** — the weight applied to each named criterion, as recorded on
  the scorecard itself, so a scorecard is self-describing: reading it back
  later never depends on remembering what the config was at run time
- **`overall`** — the weighted mean of the criterion scores over the criteria
  actually scored, clamped 0.0–1.0. When every criterion in the config's
  weight table is scored, this equals the documented weighted aggregation;
  with partial coverage (the baseline scorer) it is the mean over what was
  scored, which is stated, not hidden

A `Scorecard` derives `ReadWriter`, so it can be persisted or shipped to the
reporting fan-in through the same JSON plumbing as everything else.

## 3. Scoring config

`ScoringConfig` holds the tunable starting values from MVP section 8:

- `weights: Map[Criterion, Double]` — initial values: role fit 0.30, skill
  overlap 0.25, location fit 0.20, seniority fit 0.15, industry fit 0.10
- `model: String` — the tev1 (SystemOne) model name; the choice is not baked
  into the client, so any decision model can be configured
- `rootUrl: String` — the Ollama server root (e.g. `http://localhost:11434`)

`OllamaConfig` is not a separate type: the client takes `rootUrl` and the
per-call request takes the model name, keeping the client a thin transport.

## 4. The baseline scorer

The deterministic baseline scores only the criteria it can decide without a
model:

### Skill overlap

The worker's tech vocabulary — the tech list of every public side project —
is matched, case-insensitively, as whole words against the posting's title and
description. The score is the fraction of the worker's distinct techs found in
the posting:

- 1.0 — every tech the worker lists appears in the posting
- 0.0 — none do
- in between — the matching fraction

Word-boundary matching means "rust" does not match "rusting"; hyphenated tech
names (C#, .NET) are matched as the literal word.

### Location fit

- A posting with an `Online` location is a perfect fit (1.0) when the worker's
  profile declares willingness to work remotely — which, for this profile,
  means any non-empty `willingToMove` list (remote work requires no move to
  any listed place) — and otherwise scores as a failed fit
- A posting with a `Place` location fits fully (1.0) when the worker's
  current location is in the same city, or when that city appears in
  `willingToMove`
- Otherwise the fit is partial (0.5) when the worker is willing to move at
  all, and zero otherwise

Every criterion carries a justification stating which rule fired.

The baseline scorer is a pure object — no DB, no network, no clock — so its
tests are fully isolated and need no fixtures.

## 5. The LLM scorer

`LlmScorer` scores a posting through tev1 using an `OllamaClient`:

- The request `state` is a JSON object describing the worker profile (the
  `WorkProfile`, encoded) — the shared context for the questions
- The questions ask one `noul`-style decision per criterion the config
  weights: whether the posting matches the worker on that criterion. tev1
  returns a probability in 0.0–1.0, which becomes the criterion score
  directly (the mapping from a probability to a criterion score is identity;
  aggregation happens at the scorecard, not in the model)
- Answers are keyed by criterion name, so a question and its answer are
  matched by name, never by position
- Each returned answer becomes a `Criterion` with its score and a
  justification naming the criterion and the probability tev1 returned
- The overall is the weighted mean per the scorecard's own weights

Per-criterion thresholds and routing are **not** the scorer's concern; that
is judgment, applied later.

## 6. Scoring errors

Scoring follows the project's accounting principle: problems are collected,
not thrown. The scoring stage produces `ScoringError` values that ride
forward alongside the scored postings into the fan-in, referencing the failed
posting by stable ID.

For this unit, the error surface is:

- `Tev1Unavailable` — the Ollama server could not be reached or returned an
  error body. Recorded per posting when the LLM scorer is used and fails;
  the pipeline continues with whatever scoring did complete
- `MissingAnswer` — tev1 returned no answer for a question that was asked

The client's contract: `OllamaClient.systemOne` never throws on transport
failure — it returns the failure as an `ApiError`, mirroring the Adzuna and
Remotely clients' `Either[ApiError, T]` convention.

## 7. Tests

- `ScorecardSuite` — construction, clamping, weighted-mean overall, JSON
  round-trip
- `BaselineScorerSuite` — skill-overlap fraction and word-boundary matching;
  each location-fit rule; justification presence
- `OllamaClientSuite` — codec round-trip of the SystemOne request/response
  against fixture JSON; the choice/noul/score asymmetry (`criteria` is an
  object for choice, an array for score); error-body decoding. Transport
  itself is exercised behind an injectable send function, so the suite runs
  offline
- `LlmScorerSuite` — question construction per criterion; answer-to-
  scorecard mapping keyed by question name; unavailable-server accounting

All suites run in fully isolated environments; none touches the network.
