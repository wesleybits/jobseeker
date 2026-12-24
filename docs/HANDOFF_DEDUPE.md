# Handoff — Dedupe Implementation, Next Section

Status: **Handoff document**
Last updated: **2026-12-23**
Author: agent session 3

A briefing for the next working session. Read `docs/CACHE_SCHEMA.md` sections
4–7 first; this document orients, not replaces.

## Where we are

The dedupe design is settled (CACHE_SCHEMA.md sections 4–5) and the pieces
under it are built and tested. Full suite: 93 tests, all green.

| Piece | Where | Status |
|---|---|---|
| `dedupe_key` computation | `jobseeker/src/dedupe/DedupeKey.scala` | Done; `DedupeKeySuite` covers documented behaviors |
| Row codec, token mapping | `jobseeker/src/persistence/PostingCodec.scala` | Done; `PostingCodecSuite` covers mapping + schema round-trips |
| Anorm row reads | `PostingCodec.rowParser`, `cachedRowParser` | Done; parsers read positionally via `row.asList` |
| `CachedPosting` | `PostingCodec.scala` | Done; carries the cache-only fields the resolve pass needs |
| Schema of record | `jobseeker/resources/schema_2.sql`, `schema_version = 2` | Done; `DB.init()` applies it via `DB.schemaScript` |

## What the next section is

From CACHE_SCHEMA.md section 7, the remaining work, in dependency order:

1. **The per-field merge of design 4.4.** Given a winner and losers, inherit
   best values per field onto the winner: never-merge (`stable_id`, `raw_text`,
   `source_id`), accumulate (`posting_sources` union, `first_seen` earliest,
   `last_seen` latest, `published_epoch` null-never-overwrites-dated), and
   best-value-per-field (longest text wins for text; more specific enum wins —
   `SalaryBounded` > `Salary` > `Unlisted`). Pure Scala. Belongs in
   `jobseeker.dedupe`.
2. **The window comparison.** Per pair: both dated → `ABS(a - b) <= :window`;
   either side null → match unconditionally (decision 4.3). `:window` is a
   parameter (runs use 2, 3, or 4 days). Pure Scala; same package.
3. **The resolve pass.** Per pending duplicate block: read rows by `dedupe_key`
   (status `active` or `pending`), order by `detail_score DESC, detail_bonus
   DESC, posting_id ASC`, merge, write winner back `active`, set losers
   `superseded` with `superseded_by`. This is the first DB-touching object —
   statements written per-user, not behind a cache class (section 1). It runs
   inside `DB.usingConnection`; the transaction scope is already there
   (commit on success, rollback on throw), so no Anorm `withTransaction`.
4. **The batch writer** that drives the SQL half of section 5's protocol
   (insert fast path, `posting_sources` upsert, flag-pending `UPDATE`) and
   calls the resolve pass, batch size 500–5000.
5. **Periodic re-resolution pass** for transitive chains and stale
   `detail_score` values (section 6 caveat). Deferred until real runs show
   need; do not build speculatively.

Tests for 1–2 are pure and isolated. Tests for 3–4 run against private
`:memory:` databases via `DB(CacheConfig())` + `init()`, following the
`PostingCodecSuite` pattern: await every operation, observe through the
connection returned by `freshDb`, commit raw-connection writes.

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
  `detailBonus` are the single source of this rule; the merge must recompute
  the winner's scores after inheriting fields.
- **`status` has three values** (`active`, `pending`, `superseded`); the
  resolve pass must leave no row in `pending`. A failed batch rolls back.
- **DedupeKey rules**: NFKC → lowercase → trailing-only corporate suffix
  (punctuation-insensitive, the nine tokens only) → whitespace collapse →
  `\u001f` join. Seniority tokens and title punctuation preserved.

## Conventions to keep following

- Scala 3.9.0 whitespace syntax; `mill --no-server jobseeker.test 2>&1`.
- Tests base on documented behaviors, never implementation specifics; fully
  isolated (in-memory SQLite, no shared fixtures).
- `build.mill` is user-managed; never edit it.
- Changelog rows in `CACHE_SCHEMA.md` and `MVP.md` for every settled
  decision and implementation; `docs/ANORM.md` traps for hard-won API facts.
- Pure objects stay pure: no `DB` handle in `DedupeKey`, `PostingCodec`, or
  the merge/window functions that join them.