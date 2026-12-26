# Deduplication — design of record

Status: **Implemented**
Last updated: **2026-12-26**
Owner: wesle

The deduplication design for the pipeline's `Normalized -> Deduplicated`
stage: how postings are matched, how duplicate blocks are resolved, and how
the stage accounts for what it drops. This is the consolidated reference for
dedupe; the SQLite schema, persistence-layer selection, and `init()`
verification live in `docs/CACHE_SCHEMA.md`, which this document complements
rather than replaces.

The pipeline stage this describes:

```
SourceAdapter -> Raws -> Extracted -> Normalized -> Deduplicated -> Scored -> Report
```

---

## 1. Pieces

All under `jobseeker/src/dedupe/` unless noted. Every piece is implemented
and covered by a suite that tests documented behaviors, never implementation
specifics.

| Piece | Where | Role |
|---|---|---|
| `DedupeKey` | `dedupe/DedupeKey.scala` | Canonical `company \u001f title` key computation (section 3) |
| `WindowComparison` | `dedupe/WindowComparison.scala` | Pairwise date-window match (section 5) |
| `Merger` | `dedupe/Merger.scala` | Per-field merge of the winner, inheriting best values from losers (section 6) |
| `Resolver` | `dedupe/Resolver.scala` | The resolve pass over one duplicate block (`resolveBlock` + the connection-passing `resolveBlockOn`) |
| `BatchWriter` | `dedupe/BatchWriter.scala` | The batch writer driving the SQL half of the protocol, one transaction per batch |
| `Deduplicator` | `dedupe/Deduplicator.scala` | The pipeline stage: `Normalized -> Deduplicated` (section 2) |
| `DedupeConfig` | `core/DedupeConfig.scala` | The window (days) the stage runs with |
| `Duplicate` | `core/PipelineWrappers.scala` | The structured duplicate drop the stage records |
| Row codec / parsers | `persistence/PostingCodec.scala` | `JobPosting` ⇄ row mapping and the Anorm `RowParser`s the read-back uses |

Pure objects carry no `DB` handle: `DedupeKey`, `Merger`,
`WindowComparison`, and `PostingCodec`. DB-touching objects
(`Resolver`, `BatchWriter`, `Deduplicator`) take `db: DB` as a constructor
parameter and write their statements per-user. The `jobseeker.dedupe` package
may depend on `core` and `persistence` only.

---

## 2. The stage: `Deduplicator`

```scala
class Deduplicator(db: DB, config: DedupeConfig)(using ExecutionContext):
  def deduplicate(normalized: Normalized): Future[Deduplicated]
```

The stage is DB-touching and takes its handle as a constructor parameter, per
the `Resolver`/`BatchWriter` convention. The window comes from the
`DedupeConfig` supplied at construction, not from each call.

Per call, the stage:

1. **Writes the batch** through `BatchWriter.writeBatch(postings, window)` —
   the SQL half of the protocol (section 7) plus the resolve pass per touched
   block, one transaction per batch. An empty batch is a no-op.
2. **Reads the outcome back** through a second `DB.usingConnection`: the cache
   is the single source of truth, not an in-memory re-derivation. Rows are
   matched back to the batch by `stable_id`, so only rows the batch's own
   postings produced are attributed to it. A row that ended `superseded` is a
   duplicate drop; a row that ended `active` is a survivor.

The read-back's `SELECT` list is the contract: `PostingCodec`'s parsers read
positionally, so the query selects `PostingCodec.rowColumns` in schema order,
then `posting_id, status, superseded_by`, and the `sources` join's `kind` and
`tag`, in that order.

Sources must be pre-registered — the batch writer's contract — so an
unregistered tag fails with `UnknownSourceTag` and rolls back the batch.

---

## 3. Exact vs. cross-source dedupe

- **Exact dedupe** rides on `stable_id`, the SHA-256 of `rawText`. The
  `UNIQUE (stable_id)` constraint dedupes *within* a source only: two sources
  scraping the same posting produce different HTML wrappers, so different
  `rawText`, so different `stable_id`.
- **Cross-source dedupe** is the fuzzy rule below, keyed on `dedupe_key`.

---

## 4. `dedupe_key`

The key groups postings into fuzzy duplicate blocks. Computed in Scala, in
this order:

1. Unicode NFKC normalize.
2. Lowercase.
3. Strip corporate suffixes from the company name: `inc`, `llc`, `ltd`,
   `corp`, `co`, `plc`, `gmbh`, `bv`, `sa`, `pty`. Matching is trailing-token
   only and punctuation-insensitive: a suffix is stripped only when it is the
   *last* word, and punctuation around and inside the name is removed before
   matching, so "Acme, Inc." and "Acme Inc." produce the same key. A name like
   "Cooperative Bank" is untouched — `co` never matches anywhere but the final
   token.
4. Collapse whitespace runs to a single space, trim.
5. Join as `company \u001f title`. `\u001f` is the separator so it cannot
   appear inside either component, and the key splits unambiguously.

Deliberately **not** stripped: seniority tokens (`senior`, `junior`, `staff`,
`principal`, `iii`) and punctuation inside the title. Stripping those merges
"Software Engineer" with "Senior Software Engineer", which are different jobs
in different comp bands.

**The nine listed tokens are the whole contract.** No `incorporated`,
`corporation`, or `company` variants. The list is a fixed set under
`dedupe_key_version`; widening it is a rule change that bumps that version and
recomputes stored keys, not an implementation detail.

The key is plain canonical text, not a hash, so it can be read in the CLI and
show why two rows did not merge.

---

## 5. The date window

Rule: same company, same title, publish dates within 2–4 days.

The window is a per-run parameter in days (`DedupeConfig.windowDays`, default
3; runs use 2, 3, or 4) and is applied **per pair in Scala**, never in SQL.
Per `docs/CACHE_SCHEMA.md` 4.3, a null `published_epoch` matches any dated row
and two undated rows match each other unbounded, so the window cannot be
expressed as a single range predicate:

- both dated: match when `ABS(a - b) <= window` (seconds against
  `window` days × 86400)
- either side null: match unconditionally

Keeping the window in code means a run can compare 2, 3, or 4 days without
touching SQL, and it keeps the NULL disjunct in one place.

---

## 6. Winner selection and the merge

### Fullest wins

When two postings resolve as the same job, the copy carrying the most detail is
kept, and the winner may inherit fields from the loser. "Most detail" is the
stored `detail_score`/`detail_bonus` pair (`docs/CACHE_SCHEMA.md` 4.4),
maintained on write. Winner ordering within a block:

1. `detail_score`, descending.
2. `detail_bonus`, descending, as tie-break.
3. Lowest `posting_id`, as final tie-break, only for determinism when both rows
   are identical in detail.

> **Fixture note.** Because a tie breaks to the lowest `posting_id` — which
> follows insertion order — a test that wants a *specific* row to win must make
> it strictly fuller on `detail_score` (and `detail_bonus`), not merely longer
> in description. Two rows whose descriptions are both under 1000 characters
> tie on `detail_bonus` (it is `length / 1000`, floored), so the outcome falls
> to `posting_id`. This cost time; give the intended winner a compensation
> payload or a ≥1000-character description to win on the score pair.

### Per-field merge precedence

`Merger.merge` applies these rules onto the winner (`Merger.mergeCached` also
recomputes `dedupe_key`, `published_epoch`, and the score pair):

- **Never merged:** `stable_id`, `raw_text`, `source_id` — they describe the
  content of the row that produced them, so the winner keeps its own.
- **Accumulated, never overwritten:** `posting_sources` attribution rows are
  unioned; `first_seen` keeps the earliest, `last_seen` the latest. The
  winner's `published_epoch` keeps its own value when both sides are dated; a
  null side never overwrites a dated side, and a dated value never overwrites
  null.
- **Best-value-per-field:** `description`, `title`, `job_post_url`,
  `attendance`, `job_type`/payloads, `comp_kind`/payloads,
  `location_kind`/payloads, `company_*`. Longer text wins for text fields; the
  more specific value wins for enums:
  - Location: `Place` beats `Online`; within `Place`, the longer city wins and
    a named jurisdiction beats `NotApplicable`.
  - Employment type: `Contract` beats `FullTime`; among contracts the longer
    term wins.
  - Compensation: `SalaryBounded` > `Salary` > `Unlisted`. `Wage` is
    incomparable to salaries: it beats `Unlisted` but never displaces a salary,
    and a salary never displaces it. (`Wage` vs `Salary` precedence is a
    deferred caveat — the two are not on the same scale; see
    `docs/CACHE_SCHEMA.md` 4.4.)
  - Jurisdiction: a named jurisdiction beats `NotApplicable`; among named ones
    the longer name wins.

The merge runs in Scala, not a set-based `UPDATE`, because per-field precedence
needs an ordering that includes enum specificity, which has no clean SQL
expression.

---

## 7. The batch protocol

Single writer, so there is no lock contention; the concerns are throughput and
order-dependence. One transaction per batch, set-based over each duplicate
block. The SQL and the DDL live in `docs/CACHE_SCHEMA.md` section 5; the shape:

1. **Insert fast path** — `INSERT ... ON CONFLICT(stable_id) DO NOTHING`,
   bound per row. A source re-emitting the same `rawText` is a no-op.
2. **Attribution** — `posting_sources` upsert with
   `last_seen = MAX(last_seen, excluded.last_seen)`.
3. **Flag-pending** — every `active` row sharing a `dedupe_key` block with
   another `active` row becomes `pending`: the candidate set the resolve pass
   reads, not a decision.
4. **Resolve** — for each touched `dedupe_key`, `Resolver.resolveBlockOn`
   reads the block (ordered `detail_score DESC, detail_bonus DESC, posting_id
   ASC`), splits the tail per pair through `WindowComparison`, merges through
   `Merger.mergeCached`, writes the winner back `active` with recomputed cache
   fields, and sets losers `superseded` with `superseded_by`. Rows outside the
   window stay `active`.

The resolve pass leaves no row in `pending`: every row ends `active` (winner)
or `superseded` (loser). A batch that fails rolls back, so `pending` is only
observable inside a live batch.

Postings are grouped by `source` internally; sources must be pre-registered,
failing with `UnknownSourceTag(tag)`. `:now` is the batch timestamp, bound
once per pass, in SQLite's own `datetime('now')` format —
`YYYY-MM-DD HH:MM:SS`, UTC, space separator — so writer timestamps and schema
defaults sort lexicographically identically.

---

## 8. Stage accounting

The stage records three outcomes per posting it processes:

- **Survivor** — the posting's row ended `active`. It rides into
  `Deduplicated.postings`.
- **Duplicate drop** — the posting's row ended `superseded`. It rides into
  `Deduplicated.duplicates` as a `Duplicate`:

  ```scala
  case class Duplicate(
      posting: JobPosting,     // the dropped posting
      winnerPostingId: Long,   // the winner's posting_id (its superseded_by)
      dedupeKey: String        // the block key that grouped them
  )
  ```

  The structured shape is what lets the `Report` explain *largely why* a
  posting was dropped, per the accounting principle in `docs/MVP.md` section 2.
- **Carried forward** — `Deduplicated` carries `failures` and `rejected`
  through from the `Normalized` untouched; the stage does not interpret them.

`Scored` carries the same `Vector[Duplicate]` forward, so the accounting rides
to the fan-in.

---

## 9. Settled decisions

These were the open design questions at the dedupe stage's start; all are
settled and implemented:

| Question | Decision |
|---|---|
| Shape of `duplicates` | A structured `Duplicate` (dropped posting + winner `posting_id` + `dedupe_key`), not bare strings. `Deduplicated.duplicates` and `Scored.duplicates` are `Vector[Duplicate]`. |
| Survivor determination | Read back from the cache after `writeBatch`; the cache is the source of truth, not an in-memory re-derivation. |
| "Seen before" (insert fast-path no-op) | Silently absorbed. A posting whose `stable_id` was already cached was *seen before*, not dropped — it survives and never rides into `duplicates`. Only genuine duplicate drops (a row that ended `superseded`) are recorded. |
| Intra-batch duplicates | Resolve through the cache like any block: the resolve pass leaves the winner `active` and the loser `superseded`; the stage reads that back. |
| Window source | `DedupeConfig.windowDays` (default 3), a typed config case class in `jobseeker.core`. `CacheConfig` is reserved for general database configuration. |
| Entry point | `jobseeker.dedupe.Deduplicator(db: DB, config: DedupeConfig)` with `deduplicate(normalized: Normalized): Future[Deduplicated]`. |

**A note on re-runs.** "Seen before" absorption covers the `stable_id`
fast-path no-op only. Re-running the same duplicate-key pair against an already-
populated cache re-reports the same drop from the cache state — the cache is
the source of truth, and the resolve pass re-confirms the same ordering. This
is intended, not a bug.

---

## 10. Durable facts (do not re-learn)

- **Anorm 3.1.0 has no `anorm.parser` combinator.** Bind parameters with the
  plain name-tuple form `.on("name" -> value)`; for single-column reads that
  Anorm can't express, raw JDBC through the managed connection is the fallback
  the test suites use. `docs/ANORM.md` traps 8–10: `Row.get` is
  `private[anorm]`; SQLite boxes every INTEGER as `java.lang.Integer`, so
  widen through `Number.longValue()` instead of casting; `.as[T]` with a `.*`
  parser needs `List[T]` as the type argument.
- **The row parsers read positionally.** A query must select
  `PostingCodec.rowColumns` in schema order, then `posting_id, status,
  superseded_by, kind, tag` for the cached parser. The `SELECT` list is the
  contract.
- **Scala 3 locals that shadow a method name trip the recursive-value check.**
  `val firstSeen = firstSeen(...)` fails to compile; rename the local.
- **`:now` uses SQLite's `datetime('now')` format** — `YYYY-MM-DD HH:MM:SS`,
  UTC, space separator — so writer timestamps and schema defaults sort
  lexicographically identically. An ISO-8601 `T` separator was tried and
  backed out; don't reintroduce it.
- **SQLite's `hex()` renders BLOBs as bare uppercase hex**, no `x''` wrapper.
  The attribution `IN` list uses quoted bare-hex literals.
- **`SourceTag` has no common `tag` accessor.** Match the variants
  (`Adzuna(t)`, `Remotely(t)`, `Email(t, _)`, `RSS(t, _)`) to extract the tag
  string.
- **Test fixtures with distinct `stable_id`s.** Rows sharing one `stable_id`
  hit `UNIQUE (stable_id)` on insert. SQLite hands BLOBs back as
  `Array[Byte]`, so BLOB observations widen through `.toVector`.
- **`DB.usingConnection` opens one transaction per operation.** Nested calls
  serialize through the connection actor but each is its own transaction;
  that's why `BatchWriter` calls `Resolver.resolveBlockOn` rather than
  `resolveBlock` — one transaction per batch.
- **Fullest-wins ties break to `posting_id`.** See the fixture note in section
  6: make the intended winner strictly fuller, or the lowest-`posting_id`
  tie-break (insertion order) decides.

---

## 11. Conventions

- Scala 3.9.0 whitespace syntax; `mill --no-server jobseeker.test 2>&1`.
- Tests base on documented behaviors, never implementation specifics; fully
  isolated (in-memory SQLite via `DB(CacheConfig())` + `init()`, no shared
  fixtures). Stub-then-tests flow: write the stub + Scaladoc first, tests
  against the docs, then implement.
- `build.mill` is user-managed; never edit it.
- Changelog rows in `docs/CACHE_SCHEMA.md` and `docs/MVP.md` for every settled
  decision and implementation.
- Pure objects stay pure: no `DB` handle in `DedupeKey`, `PostingCodec`,
  `Merger`, `WindowComparison`, or `Normalizer`. DB-touching objects take
  `db: DB` and write statements per-user.
- The periodic re-resolution pass for transitive chains and stale
  `detail_score` values remains deferred (`docs/CACHE_SCHEMA.md` sections 6–7,
  `docs/MVP.md` deferred list). Do not build it speculatively.

---

## 12. Changelog

| Date | Change |
|---|---|
| 2026-12-25 | Document unified: `docs/DEDUPLICATION.md` created as the consolidated dedupe design of record, absorbing `docs/HANDOFF_DEDUPE.md` (settled decisions, durable facts, conventions). The dedupe rules and batch protocol that lived in `docs/CACHE_SCHEMA.md` sections 4–5 are summarized here with pointers to the schema doc for DDL and persistence detail. `Deduplicator`, `DedupeConfig`, and the structured `Duplicate` shape recorded as implemented. |
| 2026-12-26 | Scaladoc repoint: all `jobseeker.dedupe` source files and `PostingCodec`/`DedupeConfig` now cite this document as the design of record for dedupe rules (sections 4–7), with pointers to `CACHE_SCHEMA.md` sections 4–5 for schema detail. `ANORM.md`'s batch-protocol reference repointed to section 7 here. |