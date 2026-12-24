# Handoff — Dedupe Implementation, Next Section

Status: **Retired — the dedupe handoff is complete**
Last updated: **2026-12-23**
Author: agent session 5

> **Retirement note (2026-12-23):** this handoff has served its purpose. The
> batch writer (`jobseeker.dedupe.BatchWriter`) and `Resolver.resolveBlockOn`
> are implemented and tested; the facts below remain valid reference. The
> remaining deferred work — the periodic re-resolution pass — is tracked in
> `CACHE_SCHEMA.md` sections 6–7 and `MVP.md`'s deferred list. Future
> sessions should read `CACHE_SCHEMA.md` and `MVP.md` instead of this
> document.

A briefing for the next working session. Read `docs/CACHE_SCHEMA.md` sections
4–7 first; this document orients, not replaces.

## Where we are

The dedupe design is settled (CACHE_SCHEMA.md sections 4–5) and the pieces
under it are built and tested. Full suite: 139 tests, all green.

| Piece | Where | Status |
|---|---|---|
| `dedupe_key` computation | `jobseeker/src/dedupe/DedupeKey.scala` | Done; `DedupeKeySuite` covers documented behaviors |
| Per-field merge (design 4.4) | `jobseeker/src/dedupe/Merger.scala` | Done; `MergerSuite` covers documented behaviors |
| Row codec, token mapping | `jobseeker/src/persistence/PostingCodec.scala` | Done; `PostingCodecSuite` covers mapping + schema round-trips |
| Anorm row reads | `PostingCodec.rowParser`, `cachedRowParser` | Done; parsers read positionally via `row.asList` |
| `CachedPosting` | `PostingCodec.scala` | Done; carries the cache-only fields the resolve pass needs |
| `DB.init()` verification | `jobseeker/src/persistence/DB.scala` | Done per section 4.5; `DBSuite` covers it |
| Schema of record | `jobseeker/resources/schema_2.sql`, `schema_version = 2` | Done; `DB.init()` applies it via `DB.schemaScript` |
| Window comparison (section 5) | `jobseeker/src/dedupe/WindowComparison.scala` | Done; pure `matches(aEpoch, bEpoch, window)`; `WindowComparisonSuite` covers documented behaviors |
| Resolve pass (section 5 Scala half) | `jobseeker/src/dedupe/Resolver.scala` | Done; `resolveBlock(dedupeKey, window)`, first DB-touching object; `ResolverSuite` covers documented behaviors |

## What the next section is

From CACHE_SCHEMA.md section 7, the remaining work, in dependency order:

1. **The batch writer** that drives the SQL half of section 5's protocol
   (insert fast path with `ON CONFLICT(stable_id) DO NOTHING`,
   `posting_sources` upsert with `last_seen = MAX(...)`, flag-pending
   `UPDATE`) and calls `Resolver.resolveBlock` per pending block. Batch
   size 500–5000; `:now` bound once per pass; prepared statements bound
   per row, never string concatenation. It runs inside
   `DB.usingConnection` like the resolve pass — one transaction per
   operation — or issues `BEGIN IMMEDIATE`/`COMMIT` directly through the
   managed connection when the batch's single-transaction scope demands
   it. Tests follow the `ResolverSuite` pattern: `:memory:` databases,
   awaited operations, observation through `freshDb`'s keep-alive
   connection.
2. **Periodic re-resolution pass** for transitive chains and stale
   `detail_score` values (section 6 caveat). Deferred until real runs show
   need; do not build speculatively.

## Facts that cost us time — do not re-learn

- **Anorm 3.1.0 has no `anorm.parser` combinator.** `SqlParser.scalar[T](name)`
  does not exist either (type-parameter-only form); neither does
  `SqlParser.single[T]` or `Cols.named`. Bind parameters with the plain
  name-tuple form `.on("name" -> value)` per `docs/ANORM.md` section 4a;
  for single-column reads that Anorm can't express, raw JDBC through the
  managed connection is the fallback the test suites use. `docs/ANORM.md`
  traps 8–10
  record: `Row.get` is `private[anorm]`; SQLite boxes every INTEGER as
  `java.lang.Integer`, so widen through `Number.longValue()` instead of casting
  to `Long`; `.as[T]` with a `.*` parser needs `List[T]` as the type argument.
  Nullable INTEGER columns arrive boxed as `Integer` with NULL as the null
  reference — never as `Option` — so a nullable single-column read must go
  through `Option(rs.getObject(...))` and widen through `Number`.
- **The row parsers read positionally.** A query must select
  `PostingCodec.rowColumns` in schema order, then `posting_id, status,
  superseded_by, kind, tag` for the cached parser. The SELECT list is the
  contract; if columns are reordered in a query, the parse silently misreads.
- **Anorm sources live at** `C:\Users\wesle\AppData\Local\Coursier\cache\v1\
  https\repo1.maven.org\maven2\org\playframework\anorm\anorm_3\3.1.0` —
  the `-sources.jar` extracts cleanly; `docs/ANORM.md` was written from it.
  This project's ANORM documentation comes from the sources jar and working
  code; there is no other reference in-repo.
- **`detail_score` counts populated fields + bonuses** for compensation,
  location, employment type, publish date. `company_*` and always-defined text
  columns are excluded (NOT NULL on every row). `PostingCodec.detailScore` /
  `detailBonus` are the single source of this rule; `Merger.mergeCached`
  recomputes the winner's scores through `PostingCodec.write` after inheriting
  fields — never restate the rule.
- **`status` has three values** (`active`, `pending`, `superseded`); the
  resolve pass must leave no row in `pending`. A failed batch rolls back.
- **The batch writer's `:now` uses SQLite's own `datetime('now')`
  format** — `YYYY-MM-DD HH:MM:SS`, UTC, space separator. `MAX(last_seen,
  excluded.last_seen)` and any future time-based lookup compare these
  strings lexicographically, so writer values and schema defaults must
  sort identically. An ISO-8601 `T` separator was tried and backed out:
  `T` (0x54) sorts after a space (0x20), which silently biases every
  comparison against default-format timestamps.
- **SQLite's `hex()` renders BLOBs as bare uppercase hex**, no `x''`
  wrapper, so an `IN` list matched against `hex(stable_id)` uses quoted
  bare-hex literals. `stable_id` bytes are SHA-256 digests from
  `SourceAdapter.makeStableId`, never free text, so the literal carries
  no user-controlled content; binding per-row BLOBs into an `IN` list
  is not expressible as one statement.
- **DedupeKey rules**: NFKC → lowercase → trailing-only corporate suffix
  (punctuation-insensitive, the nine tokens only) → whitespace collapse →
  `\u001f` join. Seniority tokens and title punctuation preserved.
- **Merger enum orderings** (settled in CACHE_SCHEMA.md 4.4): `Place` beats
  `Online`; `Contract` beats `FullTime` (longer term wins among contracts);
  `SalaryBounded` > `Salary` > `Unlisted`; named jurisdiction beats
  `NotApplicable`. `Wage` vs `Salary` is a **deferred caveat** — non-displacing
  in both directions until real runs show the case in use.
- **Scala 3 `List` matchers use `::`, not `+:`.** `case head +: tail` is not a
  valid `List` matcher; `case head :: tail` is (it compiled in session 5 only
  after a user-side fix — check this before writing unapply-style matches).
- **Test fixtures with distinct `stable_id`s.** Rows sharing one `stable_id`
  hit `UNIQUE (stable_id)` on insert; parameterize the fixture so duplicate
  blocks hold real rows. SQLite also hands BLOBs back as `Array[Byte]`, so
  BLOB observations widen through `.toVector`.

## Conventions to keep following

- Scala 3.9.0 whitespace syntax; `mill --no-server jobseeker.test 2>&1`.
- Tests base on documented behaviors, never implementation specifics; fully
  isolated (in-memory SQLite, no shared fixtures). Write tests against a `???`
  stub first when the implementation doesn't exist yet — the stub-then-tests
  flow worked well for `Merger`.
- `build.mill` is user-managed; never edit it.
- Changelog rows in `CACHE_SCHEMA.md` and `MVP.md` for every settled
  decision and implementation; `docs/ANORM.md` traps for hard-won API facts.
- Pure objects stay pure: no `DB` handle in `DedupeKey`, `PostingCodec`,
  `Merger`, or `WindowComparison`. `Resolver` is the first DB-touching
  object: statements written per-user, inside `DB.usingConnection`, no
  Anorm `withTransaction`. The intended package
  dependency edges are recorded in `MVP.md` section 3: `dedupe` may depend
  on `core` and `persistence`; `scoring`, `reports`, and `drafts` will follow
  the same shape when implemented.