# Handoff — Dedupe Implementation, Next Section

Status: **Handoff document**
Last updated: **2026-12-23**
Author: agent session 4

A briefing for the next working session. Read `docs/CACHE_SCHEMA.md` sections
4–7 first; this document orients, not replaces.

## Where we are

The dedupe design is settled (CACHE_SCHEMA.md sections 4–5) and the pieces
under it are built and tested. Full suite: 118 tests, all green.

| Piece | Where | Status |
|---|---|---|
| `dedupe_key` computation | `jobseeker/src/dedupe/DedupeKey.scala` | Done; `DedupeKeySuite` covers documented behaviors |
| Per-field merge (design 4.4) | `jobseeker/src/dedupe/Merger.scala` | Done; `MergerSuite` covers documented behaviors |
| Row codec, token mapping | `jobseeker/src/persistence/PostingCodec.scala` | Done; `PostingCodecSuite` covers mapping + schema round-trips |
| Anorm row reads | `PostingCodec.rowParser`, `cachedRowParser` | Done; parsers read positionally via `row.asList` |
| `CachedPosting` | `PostingCodec.scala` | Done; carries the cache-only fields the resolve pass needs |
| `DB.init()` verification | `jobseeker/src/persistence/DB.scala` | Done per section 4.5; `DBSuite` covers it |
| Schema of record | `jobseeker/resources/schema_2.sql`, `schema_version = 2` | Done; `DB.init()` applies it via `DB.schemaScript` |

## What the next section is

From CACHE_SCHEMA.md section 7, the remaining work, in dependency order:

1. **The window comparison.** Per pair: both dated → `ABS(a - b) <= :window`;
   either side null → match unconditionally (decision 4.3). `:window` is a
   parameter (runs use 2, 3, or 4 days). Pure Scala; same package as `Merger`
   (`jobseeker.dedupe`). Suggested shape: a separate object rather than
   joining `Merger` — the merge and the window answer different questions.
   Tests are pure and isolated; write them against the stub first, the way
   `MergerSuite` was.
2. **The resolve pass.** Per pending duplicate block: read rows by `dedupe_key`
   (status `active` or `pending`), order by `detail_score DESC, detail_bonus
   DESC, posting_id ASC`, merge via `Merger`, apply the window per pair, write
   winner back `active`, set losers `superseded` with `superseded_by`. This is
   the first DB-touching object — statements written per-user, not behind a
   cache class (section 1). It runs inside `DB.usingConnection`; the
   transaction scope is already there (one transaction per operation, commit
   on success, rollback on throw), so no Anorm `withTransaction`. Tests run
   against private `:memory:` databases via `DB(CacheConfig())` + `init()`,
   following the `PostingCodecSuite` pattern: await every operation, observe
   through the connection returned by `freshDb`, commit raw-connection writes.
3. **The batch writer** that drives the SQL half of section 5's protocol
   (insert fast path, `posting_sources` upsert, flag-pending `UPDATE`) and
   calls the resolve pass, batch size 500–5000.
4. **Periodic re-resolution pass** for transitive chains and stale
   `detail_score` values (section 6 caveat). Deferred until real runs show
   need; do not build speculatively.

## Facts that cost us time — do not re-learn

- **Anorm 3.1.0 has no `anorm.parser` combinator.** `SqlParser.scalar[T](name)`
  does not exist either (type-parameter-only form). `docs/ANORM.md` traps 8–10
  record: `Row.get` is `private[anorm]`; SQLite boxes every INTEGER as
  `java.lang.Integer`, so widen through `Number.longValue()` instead of casting
  to `Long`; `.as[T]` with a `.*` parser needs `List[T]` as the type argument.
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
- **DedupeKey rules**: NFKC → lowercase → trailing-only corporate suffix
  (punctuation-insensitive, the nine tokens only) → whitespace collapse →
  `\u001f` join. Seniority tokens and title punctuation preserved.
- **Merger enum orderings** (settled in CACHE_SCHEMA.md 4.4): `Place` beats
  `Online`; `Contract` beats `FullTime` (longer term wins among contracts);
  `SalaryBounded` > `Salary` > `Unlisted`; named jurisdiction beats
  `NotApplicable`. `Wage` vs `Salary` is a **deferred caveat** — non-displacing
  in both directions until real runs show the case in use.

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
  `Merger`, or the window comparison that joins them. The intended package
  dependency edges are recorded in `MVP.md` section 3: `dedupe` may depend
  on `core` and `persistence`; `scoring`, `reports`, and `drafts` will follow
  the same shape when implemented.