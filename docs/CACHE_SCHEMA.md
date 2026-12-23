# Cache Schema Design — scala-jobseeker

Status: **Design / In progress — open items in section 7; 4.5 resolved**
Last updated: **2026-12-23**
Owner: wesle

Design notes for the durable cache: a SQLite database that stores `JobPosting`
values losslessly, deduplicates across sources, and stays portable as a single
file. This document is a checkpoint for the design work, not an implemented
schema. `build.mill` declares `org.xerial:sqlite-jdbc:3.55.0` and
`org.playframework.anorm::anorm:3.1.0`; the persistence layer is partially
stubbed: `DB` exists as a connection manager, `init()` is a documented stub.

---

## 1. Context

- The cache replaces the run-directory file tree as durable state. This
  supersedes D-005 ("Stateless MVP; run directories are the only
  persistence") and partially reverses D-007 (JDBC deferred) for cache purposes
  only.
- `jobseeker.core.CacheConfig` exists:
  `case class CacheConfig(databaseFile: Option[String] = None)`, exposing
  `jdbcUrl`. When `databaseFile` is `None`, the URL targets the private
  `:memory:` database (`jdbc:sqlite::memory:`), which is what test fixtures
  use; when defined, the value must be a valid relative path to a database
  file or a location where one should be created.
- `jobseeker.persistence.DB` exists in `jobseeker/src/persistance/DB.scala`.
  `JobPostingCache` no longer exists; it was replaced by `DB`, a connection
  manager similar to Play's `DB` object:
  - `usingConnection[A](fn: sql.Connection => A): Future[A]` runs a function
    against the managed connection. The function receives the connection as a
    given so Anorm operations can use it directly. Connections commit on
    success; a thrown exception triggers a rollback and is pushed up into the
    returned `Future`.
  - `init(): Future[Unit]` is a documented stub; its verification strategy is
    specified in section 4.5.
  - `close(): Unit` is implemented and stops the connection actor; `DB` also
    implements `AutoCloseable`, so it composes with `util.Using`.
  - Internally, a single actor serializes all work on one `java.sql.Connection`,
    preserving the single-writer property while still giving the rest of the
    application async access.
- **Database activity is implemented strictly in the objects that need to touch
  the database.** `DB` manages connections and lifecycle only; statements are
  written where they are used, not centralized behind a cache class.
- All database access is serialized through the single connection actor. There
  are no concurrent readers or writers. Some operations are inherently batched
  for throughput.
- Motivation for SQLite over a file tree: one portable file instead of a large
  directory tree, and better query flexibility over postings.

### Canonical types being stored

From `jobseeker/src/core`:

| Type | Shape |
|---|---|
| `JobPosting` | `attendance`, `compensation`, `description`, `hiringCompany`, `jobType`, `location`, `rawText`, `source`, `stableId`, `title`, `jobPostUrl`, `publishDate: Option[Instant]` |
| `Company` | `name`, `business`, `website`, `country` |
| `SourceTag` | `Adzuna(tag)`, `Remotely(tag)`, `Email(tag, address)`, `RSS(tag, url)` |
| `JobType` | `FullTime`, `Contract(termDuration, units)` |
| `ContractTermUnit` | `Days`, `Weeks`, `Months`, `Years` |
| `Attendance` | `OnSite`, `Hybrid`, `Remote` |
| `Compensation` | `Unlisted`, `Wage(usd)`, `Salary(usd)`, `SalaryBounded(min, max)` |
| `Jurisdiction` | `NotApplicable`, `State(name)`, `Territory(name)`, `Province(name)`, `Country(name)` |
| `Location` | `Online(url)`, `Place(city, federalJurisdiction, country)` |
| `Country` | `US`, `UK`, `CA` |

---

## 2. Design principles

1. **ADTs map to a discriminator column plus nullable payload columns.** Every
   ADT gets a `kind`-style column restricted by a `CHECK`, and variant payloads
   live in nullable columns guarded by `CHECK`s that encode the variant
   invariants. A `JobPosting` is reconstructible from **one row**, so the read
   path needs no joins.
2. **Storage tokens are decoupled from Scala case names.** The database stores
   `onsite`, `fulltime`, `bounded`, `not_applicable`, and so on, never `OnSite`,
   `FullTime`, `SalaryBounded`, `NotApplicable`. Renaming a case in Scala does
   not corrupt existing rows. The mapping lives in exactly one place in code.
3. **Normalization lives in Scala, not in SQL.** SQLite has no stable text
   normalization. Spelling rules out as `lower()`, `replace()`, and similar
   calls across every query scatters the same logic into five places.
4. **`Company` is inlined, not normalized.** `Company` has no identity key.
   `name` alone is fragile ("Acme, Inc." vs "Acme"), and `business` is free text
   that can differ between postings for the same employer. Inlining avoids
   inventing a dedup rule that the model does not specify. If employer-level
   aggregation is wanted later, add an explicit key to the model first.
   - User note: This is fine. Our deduplication window is narrow enough that
     an inlined company name is still useful.
5. **Nothing is deleted on dedupe.** Superseded rows are retained, because
   `rawText` exists to debug extraction and losing it means refetching when
   normalization rules are tuned.

---

## 2b. Persistence layer selection

**Decided: `org.playframework.anorm::anorm:3.1.0`**, over `org.xerial:sqlite-jdbc:3.55.0`
for the JDBC driver. Both are already declared in `build.mill`.

The scope of what the cache needs from a persistence library is narrow: SQL
interpolation with bind parameters, and result-row conversion. Anorm supplies
either and nothing else of consequence. Alternatives were rejected as follows:

| Option | Rejected because |
|---|---|
| Doobie | Pulls in Cats Effect or an `IO`-based runtime. The project's async story is `scala.concurrent.Future` throughout `SourceAdapter`; adopting a second effect system for four cache methods is a bad trade. |
| Slick | Heavy, and its compile-time query checking wants macros. Overkill for the surface area here. |
| Skunk | Operates below the SQL layer. Would mean writing the SQL layer *and* the protocol layer. |
| Hand-rolled | Viable, but the interesting parts — `SqlStr` interpolation, transaction scope — are the parts with no design decisions in them. Not worth a dependency saved. |

**Anorm's row codec machinery is not used.** Principle 1 means every row read is
a `match` on a `kind`-style discriminator column with payload nullability
 guards, and principle 2 means tokens are decoupled from case names. That mapping
is hand-written under any library choice, so Anorm contributes only the
interpolation and the column map. `Query`, `Pagination`, `Id`, and
`GeneratedMapping` are deliberately not adopted.

Anorm's `SqlState`/`Executor` transaction plumbing is also held in reserve rather
than wired up now. The batch protocol in section 5 is stale against decisions
4.1, 4.3, and 4.4, so the transaction scope cannot be written to match a final
statement shape yet. See the deferred note in section 5.

---

## 3. Schema

```sql
PRAGMA page_size = 8192;
PRAGMA foreign_keys = ON;
PRAGMA journal_mode = DELETE;

-- SourceTag: Adzuna(tag) | Remotely(tag) | Email(tag, address) | RSS(tag, url)
CREATE TABLE sources (
    source_id INTEGER PRIMARY KEY,
    kind      TEXT NOT NULL,
    tag       TEXT NOT NULL,
    address   TEXT,
    url       TEXT,
    CHECK (kind IN ('adzuna', 'remotely', 'email', 'rss')),
    CHECK (
      (kind IN ('adzuna', 'remotely')
        AND address IS NULL
        AND url IS NULL)
      OR (kind = 'email'
        AND address IS NOT NULL
        AND url IS NULL)
      OR (kind = 'rss'
        AND address IS NULL
        AND url IS NOT NULL)
    ),
    UNIQUE (tag)
);

-- JobPosting, with Company, JobType, Compensation, Location, and
-- Location's nested Jurisdiction flattened into discriminator + payload columns.
CREATE TABLE job_postings (
    posting_id   INTEGER PRIMARY KEY,

    -- Vector[Byte], SHA-256 from SourceAdapter.makeStableId.
    -- Use hex(stable_id) in the CLI to eyeball it.
    stable_id    BLOB NOT NULL CHECK (length(stable_id) = 32),

    title        TEXT NOT NULL,
    description  TEXT NOT NULL,
    job_post_url TEXT NOT NULL,
    raw_text     BLOB NOT NULL,

    -- Attendance
    attendance   TEXT NOT NULL CHECK (attendance IN ('onsite', 'hybrid', 'remote')),

    -- JobType: FullTime | Contract(termDuration, units)
    job_type       TEXT NOT NULL CHECK (job_type IN ('fulltime', 'contract')),
    contract_term  INTEGER,
    contract_units TEXT CHECK (contract_units IN ('days', 'weeks', 'months', 'years')),

    -- Compensation: Unlisted | Wage(usd) | Salary(usd) | SalaryBounded(min, max)
    comp_kind    TEXT NOT NULL CHECK (comp_kind IN ('unlisted', 'wage', 'salary', 'bounded')),
    comp_usd     INTEGER,
    comp_min_usd INTEGER,
    comp_max_usd INTEGER,

    -- Location: Online(url) | Place(city, federalJurisdiction, country)
    location_kind TEXT NOT NULL CHECK (location_kind IN ('online', 'place')),
    location_url  TEXT,
    city          TEXT,
    jur_kind      TEXT CHECK (jur_kind IN ('not_applicable', 'state', 'territory', 'province', 'country')),
    jur_name      TEXT,
    country       TEXT CHECK (country IN ('us', 'uk', 'ca')),

    -- Company, inlined. No identity key exists in the model yet.
    company_name     TEXT NOT NULL,
    company_business TEXT NOT NULL,
    company_website  TEXT NOT NULL,
    company_country  TEXT NOT NULL CHECK (company_country IN ('us', 'uk', 'ca')),

    -- Dedupe fields
    dedupe_key   TEXT NOT NULL,  -- canonical company + title, computed in code
    published_epoch INTEGER,     -- Unix epoch seconds, UTC; NULL if unknown
    status       TEXT NOT NULL DEFAULT 'active'
                 CHECK (status IN ('active', 'superseded')),
    superseded_by INTEGER REFERENCES job_postings(posting_id),

    source_id  INTEGER NOT NULL REFERENCES sources(source_id),
    first_seen TEXT NOT NULL DEFAULT (datetime('now')),

    CHECK (
      (job_type = 'fulltime'
        AND contract_term IS NULL
        AND contract_units IS NULL)
      OR (job_type = 'contract'
        AND contract_term IS NOT NULL
        AND contract_units IS NOT NULL)
    ),
    CHECK (
      (comp_kind = 'unlisted'
        AND comp_usd IS NULL
        AND comp_min_usd IS NULL
        AND comp_max_usd IS NULL)
      OR (comp_kind IN ('wage', 'salary')
        AND comp_usd IS NOT NULL
        AND comp_min_usd IS NULL
        AND comp_max_usd IS NULL)
      OR (comp_kind = 'bounded'
        AND comp_usd IS NULL
        AND comp_min_usd IS NOT NULL
        AND comp_max_usd IS NOT NULL)
    ),
    CHECK (comp_min_usd IS NULL OR comp_max_usd IS NULL OR comp_min_usd <= comp_max_usd),
    CHECK (
      (location_kind = 'online'
        AND location_url IS NOT NULL
        AND city IS NULL
        AND jur_kind IS NULL
        AND jur_name IS NULL
        AND country IS NULL)
      OR (location_kind = 'place'
        AND location_url IS NULL
        AND city IS NOT NULL
        AND jur_kind IS NOT NULL
        AND country IS NOT NULL)
    ),
    CHECK (
      jur_kind IS NULL
      OR (jur_kind = 'not_applicable'
        AND jur_name IS NULL)
      OR (jur_kind IN ('state', 'territory', 'province', 'country')    
        AND jur_name IS NOT NULL)
    ),

    UNIQUE (stable_id)
);

CREATE INDEX idx_postings_source  ON job_postings(source_id);
CREATE INDEX idx_postings_country ON job_postings(country);
CREATE INDEX idx_postings_attend  ON job_postings(attendance);
CREATE INDEX idx_postings_title   ON job_postings(title);
CREATE INDEX idx_postings_company ON job_postings(company_name);
CREATE INDEX idx_dedupe           ON job_postings(dedupe_key, published_epoch);
CREATE INDEX idx_status           ON job_postings(status) WHERE status = 'active';

-- Every source that produced a given posting. Enables cross-source attribution
-- without collapsing rows.
CREATE TABLE posting_sources (
  posting_id INTEGER NOT NULL REFERENCES job_postings(posting_id),
  source_id  INTEGER NOT NULL REFERENCES sources(source_id),
  first_seen TEXT NOT NULL DEFAULT (datetime('now')),
  last_seen  TEXT NOT NULL DEFAULT (datetime('now')),
  PRIMARY KEY (posting_id, source_id)
);

-- Normalization rule version, so it is known when dedupe_key needs recomputing.
-- schema_version tracks the section 3 DDL and is bumped on every schema edit.
CREATE TABLE schema_meta (
  key   TEXT PRIMARY KEY,
  value TEXT NOT NULL
);

INSERT INTO schema_meta VALUES ('dedupe_key_version', '1');
INSERT INTO schema_meta VALUES ('schema_version', '1');
```

### Column choices

- **`stable_id` is `BLOB`**, holding the raw `Vector[Byte]` from
  `SourceAdapter.makeStableId`. It is `UNIQUE`, so the first writer wins.
- **`raw_text` is `BLOB`**, `description` is `TEXT`. `rawText` is opaque scraped
  content and may contain NUL bytes or unpaired surrogates, which SQLite `TEXT`
  mishandles. `description` is cleaned and searchable.
- **Every `String` field is `NOT NULL`.** Scala `String` cannot represent `NULL`.
  Any `Option[String]` added to the model requires a migration.
- **`published_epoch` is Unix epoch seconds**, not an ISO string. It is
  indexable for range scans, and the window comparison works directly on
  seconds. Conversion from `publishDate: Option[String]` happens in code, per
  principle 2.
- **`dedupe_key` is plain canonical text, not a hash**, so it can be read in the
  CLI and shows why two rows did not merge. Swap to `BLOB` with a SHA-256 if the
  text is undesirable. `UNIQUE` cannot go on `dedupe_key`, because the date
  window is fuzzy.

---

## 4. Model changes required

### 4.1 Publish date (decided)

`publishDate` exists on `JobPosting` as `Option[String]`, documented as an
ISO-8601 style datetime of publication: the email's receive date for the Email
source, the stream entry date for RSS, and the best-fit field available for API
sources. `None` when nothing applies.

Both existing adapters map onto it: `Remotely` converts its Unix-seconds
`pubDate` via `Instant.ofEpochSecond`, and `Adzuna` carries its `created`
timestamp through.

**Decided:** the cache column holds **Unix epoch seconds** (integer), or NULL.

- Seconds, not milliseconds: both current adapters produce second-precision
  timestamps (Remotely's Unix-seconds `pubDate`, Adzuna's `created`), so
  milliseconds would be false precision. If a sub-second source is added
  later, widening to milliseconds is a migration.
- The earlier `posted_day` integer-day design is replaced; the column is named
  `published_epoch` in section 3 so the unit is legible at a glance.
- The window comparison (`ABS(a - b) <= :window`) works on seconds, and
  converting from `publishDate` to epoch seconds happens in code, so the
  ADT-to-column mapping stays in one place per principle 2.

**Decided (2026-12-22): `publishDate` is typed `Option[Instant]`, not
`Option[String]`.** An `Instant` is both an ISO-8601 datetime and a Unix epoch,
so the model-to-database translation is a single `getEpochSecond` call with no
string parsing anywhere in the cache path. This is implemented:

- `JobPosting.publishDate` is now `Option[Instant]`.
- An explicit `InstantReadWriter.given` keeps the JSON shape as ISO-8601 text
  rather than upickle's default epoch-millis number.
- `Remotely.extractPublishDate` maps `pubDate` via `Instant.ofEpochSecond`
  with no string round-trip.
- `Adzuna.extractPublishDate` parses its `created` ISO-8601 string with
  `Instant.parse`, treating a malformed timestamp as absent (`None`) rather
  than throwing, consistent with extract-never-throws.

### 4.3 Undated postings (decided)

Undated postings are allowed. A null `publish_date` is treated as the same value
for any other posting: when company and title match but one row has a date and
the other does not, the pair counts as a repost of the other.

This replaces the behavior the schema assumed earlier, where `posted_day IS NULL`
never matched the window because `ABS()` on a NULL operand yields NULL, leaving
undated postings to dedupe on `stable_id` alone.

Consequences to carry into the design pass:

- The window predicate is no longer a plain `ABS(a - b) <= :window`. It has to
  accept a match whenever either side is NULL, which means the cross-source
  `UPDATE` in section 5 needs a disjunct rather than a single range comparison.
- A `published_epoch IS NOT NULL AND EXISTS (...)` guard currently on that
  statement would suppress exactly the case this decision allows, so it must
  go.
- The `idx_dedupe ON (dedupe_key, published_epoch)` index is less useful for
  NULL `published_epoch` lookups than for dated ones. Worth checking whether a
  partial index is needed once the predicate is settled.

Two undated postings with the same company and title merging with each other is
intended. It is a wider merge than a dated pair gets, since a dated pair is
bounded by the window and an undated pair is not bounded at all. That is
acceptable: supplying sensible publication dates is the source adapter's
responsibility, not the cache's.

### 4.4 Winner selection: fullest wins (decided)

When two postings resolve as the same job, the copy carrying the most detail is
kept, whether that means more fields defined or a longer description.

This replaces the earlier lowest-`posting_id` tie-break, and with it removes the
order-dependence caveat: resolution no longer depends on which source happened
to ingest first.

**Column-by-column merge is allowed.** The winner may inherit fields from the
loser rather than simply replacing it. The purpose is to avoid duplicate listings
while collecting the most detail across sources, so taking the best value per
field is the point, not merely picking a row.

**Decided: how "most detail" is measured.** A single ordered rule:

1. **Populated-field count**, descending. A row with more defined fields wins.
2. **Description length**, descending, as tie-break. A longer `description`
   wins if field counts are equal.
3. **Lowest `posting_id`**, as final tie-break, only to make the outcome
   deterministic when both rows are identical in detail.

Field count is primary because the goal is collecting the most detail across
sources; a longer description on an otherwise-empty row is usually a scrape
artifact, not more information about the job.

**Decided: per-field precedence within the merge.** Taking the best value per
field implies ordering every column, not just description length:

- **Never merged:** `stable_id` and `raw_text` describe the content of the row
  that produced them, so a winner keeping its own `raw_text` must keep its own
  `stable_id`. Likewise `source_id`, which identifies the producing source.
- **Accumulated, never overwritten:** `posting_sources` attribution rows are
  unioned across merged postings; `first_seen` keeps the earliest value;
  `last_seen` on `posting_sources` keeps the latest.
- **Best-value-per-field:** `description` (longest), `title`, `job_post_url`,
  `attendance`, `job_type`/`contract_term`/`contract_units`,
  `comp_kind`/`comp_usd`/`comp_min_usd`/`comp_max_usd`,
  `location_kind`/payloads, `company_*`. A field is "defined" when its kind
  discriminates a non-null payload (e.g. `comp_kind = 'unlisted'` counts as
  defined, but the comp payload columns stay null). Where two rows both define
  a field with different values, the longer text wins for text fields and the
  more specific value wins for enums (`SalaryBounded` beats `Salary`, which
  beats `Unlisted`).

### 4.2 Open items

No open items remain. All items from the initial checkpoint are resolved:

| Item | Decision |
|---|---|
| Publish-date unit | Unix epoch **seconds**, column renamed `published_epoch`. See 4.1. |
| Undated postings | Allowed, and a null `publish_date` matches any dated row on the same `dedupe_key`. See 4.3. |
| Tie-break for winner selection | Fullest wins: populated-field count first, description length as tie-break, lowest `posting_id` for determinism. See 4.4. |
| Seniority tokens in `dedupe_key` | **Preserve.** Seniority changes the comp band, so `senior`/`junior`/`staff`/`principal`/`iii` stay in the key; "Software Engineer" and "Senior Software Engineer" remain distinct listings. See section 5. |
| Currency | **Keep USD-only.** `Compensation` is USD-denominated by contract today; no currency column. When `MVP.md`'s `CompRange` (currency, period, equity) lands in the model, it arrives with a migration adding the columns it needs. |


---

## 5. Dedupe rules

### Exact dedupe

`stableId` is SHA-256 of `rawText`. Two sources scraping the same posting
produce different HTML wrappers, so different `rawText`, so different
`stableId`. The `UNIQUE (stable_id)` constraint therefore dedupes **within** a
source only. Cross-source dedupe is the separate fuzzy rule below.

### Cross-source dedupe

Rule: same company, same title, publish dates within 2–4 days.

`dedupe_key` is computed in Scala, in this order:

1. Unicode NFKC normalize.
2. Lowercase.
3. Strip corporate suffixes from the company: `inc`, `llc`, `ltd`, `corp`,
   `co`, `plc`, `gmbh`, `bv`, `sa`, `pty`.
4. Collapse whitespace runs to a single space, trim.
5. Join as `company \u001f title`. `\u001f` is used as the separator so it cannot
   appear inside either component.

Deliberately **not** stripped: seniority tokens (`senior`, `junior`, `staff`,
`principal`, `iii`) and punctuation inside the title. Stripping those merges
"Software Engineer" with "Senior Software Engineer", which are different jobs in
different comp bands.

### Batch protocol

Single writer, so there is no lock contention. The concerns are throughput and
the order-dependence of resolution. One transaction per batch, set-based rather
than read-modify-write per posting.

```sql
BEGIN IMMEDIATE;

-- Exact-duplicate fast path. Same source re-emitting the same rawText.
INSERT INTO job_postings (
    stable_id, title, description, job_post_url, raw_text,
    attendance, job_type, contract_term, contract_units,
    comp_kind, comp_usd, comp_min_usd, comp_max_usd,
    location_kind, location_url, city, jur_kind, jur_name, country,
    company_name, company_business, company_website, company_country,
    source_id, dedupe_key, published_epoch, first_seen
)
VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
ON CONFLICT(stable_id) DO NOTHING;

-- Attribute every source that produced a posting.
INSERT INTO posting_sources (posting_id, source_id, last_seen)
SELECT posting_id, source_id, :now FROM job_postings
ON CONFLICT(posting_id, source_id) DO UPDATE SET last_seen = excluded.last_seen;

-- Cross-source pass: supersede the higher-id row in each fuzzy block.
UPDATE job_postings
SET status = 'superseded',
  superseded_by = (
    SELECT w.posting_id
    FROM job_postings w
    WHERE w.dedupe_key   = job_postings.dedupe_key
      AND w.status       = 'active'
      AND w.posting_id  <> job_postings.posting_id
      AND ABS(w.posted_day - job_postings.posted_day) <= :window
    ORDER BY w.posting_id
    LIMIT 1
    )
WHERE status = 'active'
  AND posted_day IS NOT NULL
  AND EXISTS (
    SELECT 1
    FROM job_postings w
    WHERE w.dedupe_key   = job_postings.dedupe_key
      AND w.status       = 'active'
      AND w.posting_id  <> job_postings.posting_id
      AND w.posted_day   IS NOT NULL
      AND ABS(w.posted_day - job_postings.posted_day) <= :window
  );

COMMIT;
```

Batch size in the 500–5000 range. Prepared statements bound per row; never
string concatenation. `:window` is a bound parameter rather than a constant so
runs can use 2, 3, or 4 and be compared.

**Deferred.** This statement is stale against the decisions made since: it still
uses `posted_day` integer days rather than epoch seconds, `ORDER BY
w.posting_id` rather than fullest-wins, and a `posted_day IS NOT NULL` guard
that suppresses the undated-match case from 4.3. Reworking it is held until the
intended usage of the database is settled, since it is hard to discuss update
semantics before the read and write patterns are known. Column names in this
block should be read as pre-rename; the schema of record uses
`published_epoch`.

It carries a fourth staleness as of the Anorm selection: the transaction scope
has not been written, so there is no decided shape for how `BEGIN IMMEDIATE` /
`COMMIT` map onto Anorm's `SqlState`. Anorm's `withTransaction` is the natural
fit, but it should not be wired to a statement that is still being reworked.

---

## 6. Caveats

- **Order dependence.** Resolved in 4.4: fullest wins, so resolution no longer
  depends on insertion order. The batch statement in section 5 still uses
  `ORDER BY w.posting_id` and has not been updated.
- **Transitive chains.** If A supersedes B and B supersedes C, C's winner is B,
  which is itself superseded. Fullest-wins does not by itself collapse this,
  since a row can be superseded while still carrying the most detail. Chains
  straddling batch boundaries will not resolve exactly. Add a periodic
  re-resolution pass rather than trying to make it exact in one statement.
- **Undated postings.** Resolved in 4.3: a null `published_epoch` matches any
  dated row on the same `dedupe_key`, so undated postings dedupe cross-source
  rather than falling back to `stable_id` alone. The batch statement in section
  5 has not been updated for this yet; its NULL guard suppresses the case.
- **`page_size` must be set before any table exists.** It cannot change later
  without a `VACUUM`.
- **Journal mode is `DELETE`, not `WAL`.** A single-writer actor could safely
  use WAL for throughput, but WAL writes `-wal` and `-shm` sidecars, and copying
  only the `.db` loses uncommitted frames. That contradicts the portability
  reason for choosing SQLite. If WAL is adopted anyway, the actor needs
  `PRAGMA wal_checkpoint(TRUNCATE)` on shutdown.
- **`MVP.md` was out of sync; now realigned.** Its stale sections 1, 5, and
  acceptance criteria were removed in an earlier pass, and section 8 now
  points here for dedupe. As of 2026-12-23 its package table also lists
  `jobseeker.persistence` and `jobseeker.normalization` instead of the removed
  `jobseeker.caching`. No further conflicts are known.

---

## 7. Not yet done

- Row codec mapping `JobPosting` to and from these columns, using the token
  mapping. `publishDate: Option[Instant]` maps directly via
  `getEpochSecond`/`ofEpochSecond`. Hand-written regardless of library choice;
  see section 2b.
- The `dedupe_key` normalization function.
- The database-touching objects themselves — statements are written per-user,
  not behind a cache class (section 1).
- `DB.init()` against the section 4.5 verification strategy, including its
  exception cases. Currently a documented stub.

### Resolved since the initial checkpoint

- JDBC driver dependency. `build.mill` now declares `org.xerial:sqlite-jdbc:3.55.0`
  and `org.playframework.anorm::anorm:3.1.0`. This item is closed.

### Deferred by decision

- Cross-version upgrade path for `schema_version`. Deferred until an actual
  upgrade need exists; see section 4.5.
- Fixture and test plan. When written, database-touching tests will need an
  in-memory or temp-file SQLite database to stay isolated; that is achievable
  without external fixtures.

---

## 4.5 Schema verification (`init()`)

**Decided: `schema_meta` version check plus create-if-absent.**

`init()` creates the schema when the database file is absent, and otherwise
reads `schema_meta` for the `schema_version` key and compares it against the
version the current DDL declares. Failures throw; see the failure cases below.
A version bump accompanies every edit to the section 3 DDL.

We cannot ignore the case where `schema_version` is absent, but there's still
something stored in the database. We shall not overwrite someone else's database,
so the most responsible action here would be to halt any further action and
throw an exception.

Rejected alternatives:

| Option | Rejected because |
|---|---|
| DDL text comparison | SQLite normalizes stored DDL in `sqlite_master`, so a string diff against section 3 will not match without re-parsing what was stored. |
| Create-if-absent only | Leaves a verifiable failure branch in `init()` unreachable. A schema drift would surface later as a CHECK or column error rather than at `init()`. |
| Constraint probing | Attempt rows violating each `CHECK` and confirm rejection. Checks behavior rather than text, which is attractive, but it writes to the database as a side effect of `init()`. Worth revisiting if the version check proves insufficient. |

### Failure cases

`init()` returns `Future[Unit]`, and failures surface as failed `Future`s. The
verification proceeds in two parts:

**Part 1 — check the schema and version:**

1. `schema_meta` exists with columns `key TEXT PRIMARY KEY` and
   `value TEXT NOT NULL`, and
   `(SELECT value FROM schema_meta WHERE key = "schema_version") = "1"` —
   do nothing; the schema is known and up-to-date.
2. `schema_meta` does not exist — continue to part 2.
3. The `schema_version` value is anything other than `"1"` — fail with
   `MismatchingSchemaVersion(<found version number>)`.

**Part 2 — check the database contents:**

1. The database is new, or contains no schema — apply the schema script in
   `jobseeker/resources/schema_1.sql`.
2. The database contains a schema without `schema_version` — fail with
   `NotOurDatabase(<database file path>)`. We shall not overwrite or alter an
   existing database belonging to another application.

**Exception shape.** The two failures are `case class`es extending
`Exception`, so they pattern-match by type and carry the reporting payload
(`MismatchingSchemaVersion(foundVersion: String)`,
`NotOurDatabase(databaseFile: String)`). Since they extend `Exception`, a
`case` match also works for extraction in `catch` blocks:

```scala
init().failed.map {
  case MismatchingSchemaVersion(found) => ...
  case NotOurDatabase(path) => ...
}
```

`unapply` is not needed on top of `case class`; Scala 3 `case class`es already
companion `unapply` for pattern matching.

Applying `schema_1.sql` to a new database can itself throw — a corrupt or
locked file underneath, for example. That is not given a dedicated exception
class; the underlying JDBC exception propagates into the returned `Future`
via `usingConnection`'s rollback-and-fail behavior.

Both named failures are exceptional: `init()` is expected to succeed silently
when the schema is already current or when it can be created from scratch, so
there are no recoverable failure values to return.

The version is bumped by hand. That is a known weakness: it can drift from
reality if a DDL edit forgets the bump. The mitigation is procedural rather
than mechanical — the bump is part of any schema edit, recorded in section 8.
Though a weakness, this is an acceptable one since we don't expect to need much
in the way of migrations. A better migration mechanism can be introduced later.

`dedupe_key_version` stays separate from `schema_version`. The former tracks the
section 5 normalization rules, which change independently of the DDL.

### Upgrades (future work, deferred)

Upgrading a database from one `schema_version` to another is deliberately out of
scope. There is no application yet, only parts of one, so no deployed database
can be ahead of or behind the DDL. When a real upgrade need emerges, its design
will be written here at that time; until then, `MismatchingSchemaVersion`
simply refuses to run rather than guessing at a migration.

---

## 8. Changelog

| Date | Change |
|---|---|
| 2026-12-18 | Initial design checkpoint: schema, mapping principles, dedupe rules, caveats |
| 2026-12-18 | Noted `publishDate` defined on `JobPosting` as `Option[String]`; flagged for consideration next pass |
| 2026-12-18 | Decided: undated postings allowed; null `publish_date` matches any dated row on the same `dedupe_key` |
| 2026-12-18 | Decided: two undated postings sharing company and title merge; source adapters own publication-date quality |
| 2026-12-18 | Decided: publish dates normalize to Unix epoch timestamp or null, replacing the integer-day column |
| 2026-12-18 | Decided: fullest wins for duplicate resolution, replacing the lowest-id tie-break |
| 2026-12-18 | Noted: batch update protocol deferred until cache usage is settled |
| 2026-12-18 | Decided: column-by-column merge allowed, so the winner may inherit fields from the loser |
| 2026-12-22 | Design pass: publish dates settled as Unix epoch seconds; `posted_day` renamed to `published_epoch` |
| 2026-12-22 | Decided: fullest-wins measured by populated-field count, description length as tie-break, lowest `posting_id` for determinism |
| 2026-12-22 | Decided: per-field merge precedence documented (never-merge, accumulate, best-value fields) |
| 2026-12-22 | Decided: seniority tokens preserved in `dedupe_key` |
| 2026-12-22 | Decided: compensation stays USD-only; currency arrives with a migration if `CompRange` lands |
| 2026-12-22 | All open questions from the initial checkpoint closed; section 4.2 has no open items |
| 2026-12-22 | Decided and implemented: `JobPosting.publishDate` retyped to `Option[Instant]` with an explicit ISO-8601 upickle ReadWriter; both adapters updated |
| 2026-12-22 | Correct SQL code style to comply with SQLite3 CLI quirks and grammar |
| 2026-12-22 | Decided: Anorm 3.1.0 selected as the persistence layer over Doobie, Slick, Skunk, and hand-rolling; recorded as section 2b |
| 2026-12-22 | Noted: Anorm's row codec and `SqlState` machinery deliberately unused; token mapping hand-written under any choice |
| 2026-12-22 | Noted: batch protocol carries a fourth staleness — transaction scope unwritten against Anorm |
| 2026-12-22 | Decided: `init()` verifies via `schema_meta` `schema_version` plus create-if-absent; recorded as section 4.5 |
| 2026-12-22 | Added `schema_version` seed row to `schema_meta`; bumped by hand on every DDL edit |
| 2026-12-22 | Corrected stale claim in section 7: `sqlite-jdbc` and `anorm` are already declared in `build.mill` |
| 2026-12-22 | Reopened section 4.2: `init()` verification was undocumented despite "no open items" |
| 2026-12-23 | Section 4.5 expanded with escape clause to avoid overwriting data Jobseeker doesn't own |
| 2026-12-23 | Relocate `init()` from `JobPostingCache` to `DB`; we may want this to persist other things, too |
| 2026-12-23 | `JobPostingCache` removed; section 1 rewritten around `jobseeker.persistence.DB` (`usingConnection`, stubbed `init()`, implemented `close()`) |
| 2026-12-23 | Decided: database activity lives strictly in the objects that need it; `DB` is connection management only |
| 2026-12-23 | Corrected section numbering: `init()` verification lives in 4.5; the escape-clause changelog entry that pointed at 4.2 now points at 4.5 |
| 2026-12-23 | Noted: `docs/MVP.md` still lists `jobseeker.caching` / `JobPostingCache` in its package table; needs its own pass |
| 2026-12-23 | `MVP.md` realigned: package table updated to `jobseeker.persistence` and `jobseeker.normalization`; section 6 caveat closed |
| 2026-12-23 | Decided: `init()` failure flow written as two explicit parts (schema/version check, then contents check) |
| 2026-12-23 | Decided: failures are `case class` exceptions `MismatchingSchemaVersion(foundVersion)` and `NotOurDatabase(databaseFile)`; no `unapply` needed beyond the case-class default |
| 2026-12-23 | Added exception cases for `init()` in section 4.5; failures surface as failed `Future`s |
| 2026-12-23 | Noted: cross-version upgrades deferred until an actual upgrade need exists |
| 2026-12-23 | Noted: `init()` applies `jobseeker/resources/schema_1.sql`; `CacheConfig` exposes `jdbcUrl` |
| 2026-12-23 | `CacheConfig.databaseFile` retyped to `Option[String]`, defaulting to the private `:memory:` database for test fixtures; `jdbcUrl` documented and corrected |
| 2026-12-23 | `DBSuite` written against the `DB` Scaladoc: isolated in-memory databases per test, observation helpers on the connection returned by `usingConnection`; only `init()`-dependent tests remain red against the stub |
