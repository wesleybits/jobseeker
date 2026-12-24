# Handoff — Deduplicate Pipeline Stage

Status: **Handoff document**
Last updated: **2026-12-23**
Author: agent session 6

A briefing for the next working session: implementing the pipeline's
`Normalized -> Deduplicated` stage. Read `docs/CACHE_SCHEMA.md` sections 5–7
first; this document orients, not replaces.

## Where we are

The dedupe machinery is built and tested. Full suite: 160 tests, all green.

| Piece | Where | Status |
|---|---|---|
| `dedupe_key` computation | `jobseeker/src/dedupe/DedupeKey.scala` | Done; `DedupeKeySuite` covers documented behaviors |
| Per-field merge (design 4.4) | `jobseeker/src/dedupe/Merger.scala` | Done; `MergerSuite` covers documented behaviors |
| Row codec, token mapping, Anorm parsers | `jobseeker/src/persistence/PostingCodec.scala` | Done; `PostingCodecSuite` covers mapping + round-trips |
| `DB.init()` verification | `jobseeker/src/persistence/DB.scala` | Done per section 4.5; `DBSuite` covers it |
| Window comparison (section 5) | `jobseeker/src/dedupe/WindowComparison.scala` | Done; pure `matches(aEpoch, bEpoch, window)` |
| Resolve pass (section 5 Scala half) | `jobseeker/src/dedupe/Resolver.scala` | Done; `resolveBlock` + `resolveBlockOn` (connection-passing variant) |
| Batch writer (section 5 SQL half) | `jobseeker/src/dedupe/BatchWriter.scala` | Done; `writeBatch(postings, window)`, one transaction per batch |
| Normalize stage | `jobseeker/src/normalization/Normalizer.scala` | Done; `normalize(Extracted): Normalized`, `NormalizerSuite` covers it |
| Schema of record | `jobseeker/resources/schema_2.sql`, `schema_version = 2` | Done |

The `Normalized -> Deduplicated` stage does **not** exist yet. That is the
next piece of work.

## What the next stage is

The pipeline (`docs/MVP.md` section 2):

```
SourceAdapter -> Raws -> Extracted -> Normalized -> Deduplicated -> Scored -> Report
```

The dedupe stage takes a `Normalized` (`jobseeker/src/core/PipelineWrappers.scala`)
and returns a `Deduplicated`:

```scala
case class Deduplicated(
    postings: Vector[JobPosting],   // survivors
    failures: Vector[ExtractFailure], // carried forward from Extracted
    rejected: Vector[Rejected],       // carried forward from Normalized
    duplicates: Vector[String]        // dropped as duplicates, with what they collided with
)
```

The accounting principle (`MVP.md` section 2): everything the pipeline takes
out rides forward. The normalize stage already carries `failures` and
`rejected` through; the dedupe stage adds `duplicates` and carries all three
forward unchanged.

The stage composes the cache pieces that exist:

1. `BatchWriter.writeBatch(postings, window)` writes the batch into the
   SQLite cache and resolves every duplicate block it touches — insert fast
   path, `posting_sources` upsert, flag-pending `UPDATE`, then
   `Resolver.resolveBlockOn` per touched `dedupe_key`, one transaction.
2. After the write, read the block state back to determine which postings
   survived: a posting whose row ended `active` is a survivor; a posting
   whose row ended `superseded` (or whose `stable_id` collided with an
   existing row) is a duplicate drop. `PostingCodec`'s parsers and
   `rowColumns` are the read path; the SELECT list is the contract.
3. The dropped postings populate `duplicates`. The carried-forward vectors
   pass through untouched.

## Open design questions to settle first

These are real decisions, not mechanical wiring — settle them with the user
before writing code:

- **`duplicates: Vector[String]` shape.** The placeholder type is `String`,
  but the accounting principle wants the `Report` to explain *largely why*.
  A bare string may be too thin: consider whether drops should carry the
  posting (like `Rejected` does) or a structured pair (dropped posting +
  what it collided with — winner `posting_id`, `stable_id`, or `dedupe_key`).
  Changing `Deduplicated`/`Scored` is a `PipelineWrappers.scala` edit; the
  wrappers are documented placeholders, so changing them is expected.
- **Intra-batch duplicates.** Two postings in the same `Normalized` sharing
  a `dedupe_key` never reach the cache as separate rows — the writer's
  insert fast path dedupes on `stable_id`, and the flag-pending + resolve
  pass merges same-key blocks. But the stage's output wants the *survivor*
  per block. Within one run's batch, the winner of a block is whichever row
  the resolve pass leaves `active`; the loser is `superseded` with
  `superseded_by`. Reading that back is the mechanism — decide whether the
  stage reads through the cache or computes survivors in-memory first.
- **What "seen before" means for the report.** A posting whose `stable_id`
  was already in the cache (insert fast-path no-op) is not a duplicate drop
  in the accounting sense — it was seen before, not dropped. Decide whether
  that case rides into `duplicates` or is silently absorbed.
- **Window parameter.** `writeBatch` takes `window: Int` (days). The stage
  needs a source for it — a config value, a hardcoded default (2–4 per
  section 5), or a parameter threaded from the run. `CacheConfig` currently
  carries only `databaseFile`.
- **Stage entry point shape.** Where the function lives (a `Deduplicator`
  object in `jobseeker.dedupe`? a method on a stage object?), and whether
  it owns a `DB` handle or receives one. The convention so far: DB-touching
  objects take `db: DB` as a constructor parameter (`Resolver`, `BatchWriter`).

## Facts that cost us time — do not re-learn

- **Anorm 3.1.0 has no `anorm.parser` combinator.** Bind parameters with the
  plain name-tuple form `.on("name" -> value)` per `docs/ANORM.md` section
  4a; for single-column reads that Anorm can't express, raw JDBC through the
  managed connection is the fallback the test suites use. `docs/ANORM.md`
  traps 8–10: `Row.get` is `private[anorm]`; SQLite boxes every INTEGER as
  `java.lang.Integer`, so widen through `Number.longValue()` instead of
  casting; `.as[T]` with a `.*` parser needs `List[T]` as the type argument.
- **The row parsers read positionally.** A query must select
  `PostingCodec.rowColumns` in schema order, then `posting_id, status,
  superseded_by, kind, tag` for the cached parser. The SELECT list is the
  contract.
- **Scala 3 locals that shadow a method name trip the recursive-value
  check.** `val firstSeen = firstSeen(...)` fails to compile; rename the
  local. This bit twice in session 6.
- **`:now` uses SQLite's `datetime('now')` format** — `YYYY-MM-DD HH:MM:SS`,
  UTC, space separator — so writer timestamps and schema defaults sort
  lexicographically identically. An ISO-8601 `T` separator was tried and
  backed out; don't reintroduce it.
- **SQLite's `hex()` renders BLOBs as bare uppercase hex**, no `x''`
  wrapper. `BatchWriter`'s attribution `IN` list uses quoted bare-hex
  literals.
- **`SourceTag` has no common `tag` accessor.** Match the variants
  (`Adzuna(t)`, `Remotely(t)`, `Email(t, _)`, `RSS(t, _)`) to extract the
  tag string; `BatchWriter.sourceId` and the test fixtures both do this.
- **Test fixtures with distinct `stable_id`s.** Rows sharing one
  `stable_id` hit `UNIQUE (stable_id)` on insert. SQLite hands BLOBs back
  as `Array[Byte]`, so BLOB observations widen through `.toVector`.
- **`DB.usingConnection` opens one transaction per operation.** Nested
  calls serialize through the connection actor but each is its own
  transaction; that's why `BatchWriter` calls `Resolver.resolveBlockOn`
  rather than `resolveBlock` — one transaction per batch.

## Conventions to keep following

- Scala 3.9.0 whitespace syntax; `mill --no-server jobseeker.test 2>&1`.
- Tests base on documented behaviors, never implementation specifics; fully
  isolated (in-memory SQLite via `DB(CacheConfig())` + `init()`, no shared
  fixtures). Stub-then-tests flow: write the stub + Scaladoc first, tests
  against the docs, then implement. This flow worked for every piece above.
- `build.mill` is user-managed; never edit it.
- Changelog rows in `CACHE_SCHEMA.md` and `MVP.md` for every settled
  decision and implementation.
- Pure objects stay pure: no `DB` handle in `DedupeKey`, `PostingCodec`,
  `Merger`, `WindowComparison`, or `Normalizer`. DB-touching objects
  (`Resolver`, `BatchWriter`) take `db: DB` and write statements per-user.
  Package edges: `dedupe` may depend on `core` and `persistence`; the
  dedupe stage will live in `jobseeker.dedupe` per `MVP.md` section 3.
- The periodic re-resolution pass for transitive chains and stale
  `detail_score` values remains deferred (`CACHE_SCHEMA.md` sections 6–7,
  `MVP.md` deferred list). Do not build it speculatively.