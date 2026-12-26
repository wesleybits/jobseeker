# Handoff — Documentation Cleanup Follow-ups

Status: **Follow-ups complete — documentation cleanup finished**
Last updated: **2026-12-26**
Author: agent session 7

A short list of remaining documentation-consistency items from the dedupe-doc
unification. The main work is done; these are the loose ends.

## What was done (2026-12-25)

- **`docs/DEDUPLICATION.md` created** — the consolidated dedupe design of
  record: pieces table, the `Deduplicator` stage, `dedupe_key` rules, the date
  window, fullest-wins + per-field merge, the batch protocol shape, stage
  accounting (`Duplicate`), the settled-decisions table, durable facts,
  conventions, and a changelog.
- **`docs/HANDOFF_DEDUPE.md` deleted** — its settled decisions, durable facts,
  and conventions were absorbed into `DEDUPLICATION.md`.
- **`docs/CACHE_SCHEMA.md`** — header now points at `DEDUPLICATION.md`; a
  changelog row records the unification. The file keeps the schema DDL,
  persistence-layer selection, and `init()` verification (sections 1–3, 2b,
  4.5, 8). Its sections 4–5 still hold the detailed dedupe rules that
  `DEDUPLICATION.md` summarizes with pointers.
- **`docs/MVP.md`** — section 1b index row for `HANDOFF_DEDUPE.md` replaced
  with `DEDUPLICATION.md`; section 2 records the implemented dedupe stage;
  section 4's config table gains `DedupeConfig`; three changelog rows added.
- **`docs/normalization/Normalizer.md`** — its two "dedupe is specified in
  `docs/CACHE_SCHEMA.md` section 5" pointers repointed to
  `docs/DEDUPLICATION.md`.

## Remaining follow-ups

1. **Code Scaladoc pointers.** Several source files still cite
   `docs/CACHE_SCHEMA.md` section 5 / design 4.4 for the dedupe rules:
   - `jobseeker/src/dedupe/DedupeKey.scala`
   - `jobseeker/src/dedupe/Merger.scala`
   - `jobseeker/src/dedupe/Resolver.scala`
   - `jobseeker/src/dedupe/BatchWriter.scala`
   - `jobseeker/src/dedupe/Deduplicator.scala`
   - `jobseeker/src/dedupe/WindowComparison.scala` (check)
   - `jobseeker/src/persistence/PostingCodec.scala` (check)

   The references are not wrong — `CACHE_SCHEMA.md` sections 4–5 still carry
   the detailed rules, and `DEDUPLICATION.md` points there too — but for
   consistency the dedupe-rule citations in the `jobseeker.dedupe` package
   should name `docs/DEDUPLICATION.md` as the design of record (a pointer like
   "per `docs/DEDUPLICATION.md` section 4; details in
   `docs/CACHE_SCHEMA.md` sections 4–5" works well). Decide whether to do the
   full repoint or leave the code citing the schema doc.

2. **`docs/ANORM.md`** has two "CACHE_SCHEMA.md section 5" references (the
   batch-protocol shape at ~line 200 and the `DB.init()` script note at
   ~line 266). The first describes the cache's batch protocol, whose design of
   record is now `DEDUPLICATION.md` section 7; consider repointing. The second
   is about `init()`/schema application, which genuinely lives in
   `CACHE_SCHEMA.md` — leave it.

3. **Verify no dangling references.** Run
   `findstr /S /I /M /C:"HANDOFF_DEDUPE" docs\*.md jobseeker\src\*.scala jobseeker\test\src\*.scala AGENTS.md README.md`
   and confirm nothing still cites the deleted file.

## Follow-ups completed (2026-12-26)

1. **Code Scaladoc pointers repointed.** All `jobseeker.dedupe` package
   files and `PostingCodec` now cite `docs/DEDUPLICATION.md` as the design of
   record for dedupe rules, with pointers to `docs/CACHE_SCHEMA.md` sections
   4–5 for schema detail. Specifically:
   - `DedupeKey.scala` — top-level Scaladoc now cites `DEDUPLICATION.md` section 4
   - `Merger.scala` — top-level Scaladoc and inline comment now cite `DEDUPLICATION.md` section 6
   - `Resolver.scala` — top-level Scaladoc now cites `DEDUPLICATION.md` section 7
   - `BatchWriter.scala` — top-level Scaladoc and inline comments now cite `DEDUPLICATION.md` sections 5–7
   - `Deduplicator.scala` — top-level Scaladoc now cites `DEDUPLICATION.md` section 7
   - `WindowComparison.scala` — top-level Scaladoc and inline comments now cite `DEDUPLICATION.md` section 5
   - `PostingCodec.scala` — `CachedPosting` and `detailScore`/`detailBonus` Scaladoc now cite `DEDUPLICATION.md` section 6
   - `DedupeConfig.scala` — Scaladoc now cites `DEDUPLICATION.md` section 5

2. **`docs/ANORM.md` batch-protocol reference repointed.** The section 4b
   `BatchSql` paragraph now cites `DEDUPLICATION.md` section 7 (with pointer to
   `CACHE_SCHEMA.md` sections 4–5). The section 6 `DB.init()` script note
   correctly continues to cite `CACHE_SCHEMA.md` section 1 (the design principle
   lives there).

3. **Dangling `HANDOFF_DEDUPE` references verified.** `findstr` confirms the
   only remaining mentions are historical changelog entries in `HANDOFF_DOCS.md`,
   `DEDUPLICATION.md`, `CACHE_SCHEMA.md`, and `MVP.md` — all recording the
   deletion, none pointing at a live file that no longer exists.

4. **Build and tests green.** `mill --no-server jobseeker.compile 2>&1` and
   `mill --no-server jobseeker.test 2>&1` both succeed; 173 tests pass.

---

## Facts worth keeping

- The dedupe stage is fully implemented and green: 173 tests pass
  (`mill --no-server jobseeker.test 2>&1`).
- Settled dedupe design decisions are recorded in
  `docs/DEDUPLICATION.md` section 9; the fixture caveat about fullest-wins
  ties breaking to `posting_id` is in section 6 and section 10.
- `build.mill` is user-managed; never edit it.
