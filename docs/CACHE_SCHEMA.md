# Cache Schema Design — scala-jobseeker

Status: **Design complete for dedupe; persistence layer implemented (`DB` with full `init()` verification)**
Last updated: **2026-12-25**
Owner: wesle

Design notes for the durable cache: a SQLite database that stores `JobPosting`
values losslessly, deduplicates across sources, and stays portable as a single
file. The dedupe design — key computation, duplicate blocks, winner selection,
and the batch protocol — is settled against the decisions in section 4; the
persistence and dedupe key pieces under it are built and tested, and section 7
lists what remains. `build.mill` declares `org.xerial:sqlite-jdbc:3.55.0` and
`org.playframework.anorm::anorm:3.1.0`; the persistence layer is implemented:
`DB` exists as the connection manager and `init()` carries the full section
4.5 verification, covered by `DBSuite`.

The dedupe design itself — `dedupe_key` rules, the date window, fullest-wins
winner selection, the per-field merge, the batch protocol's shape, and the
`Deduplicator` stage — is consolidated in `docs/DEDUPLICATION.md`, the design
of record for deduplication. This document keeps the schema DDL, the
persistence-layer decisions, and the `init()` verification; `DEDUPLICATION.md`
cross-references the sections here rather than duplicating them.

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
- `jobseeker.persistence.DB` exists in `jobseeker/src/persistence/DB.scala`.
  `JobPostingCache` no longer exists; it was replaced by `DB`, a connection
  manager similar to Play's `DB` object:
  - `usingConnection[A](fn: sql.Connection => A): Future[A]` runs a function
    against the managed connection. The function receives the connection as a
    given so Anorm operations can use it directly. The manager opens one
    transaction per operation (`autoCommit` off); the connection commits on
    success and a thrown exception triggers a rollback, pushed up into the
    returned `Future`.
  - `init(): Future[Unit]` is implemented per section 4.5: it checks
    `schema_meta` against `DB.currentSchemaVersion`, applies
    `DB.schemaScript` to a new database, and fails with
    `DB.MismatchingSchemaVersion` or `DB.NotOurDatabase` otherwise.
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

**Anorm's `RowParser` *is* used for row reads.** `PostingCodec` exposes
`rowParser` and `cachedRowParser` so queries through `DB.usingConnection`
parse rows through Anorm rather than raw JDBC. What the codec hand-writes is
the token mapping itself, not the row plumbing: the parsers read columns
through the row's public `asList` API positionally — `Row.get` is
package-private to Anorm, and 3.1.0 has no `anorm.parser` combinator — so a
query must select `PostingCodec.rowColumns` in schema order. NULL columns
arrive as `None` and INTEGER columns boxed as `Integer` are widened through
`Number` rather than cast. `ColumnTypeMismatch` surfaces a column that holds
an unexpected type.

Anorm's `SqlState`/`Executor` transaction plumbing is also held in reserve rather
than wired up now. The batch protocol in section 5 is settled, and it does not
need Anorm's plumbing: `DB.usingConnection` already commits on success and rolls
back on a thrown exception, which is the transaction scope a batch requires.
`BEGIN IMMEDIATE` and `COMMIT` can be issued directly through the managed
connection when the batch writer is implemented.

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

    -- Fullest-wins detail measure, maintained on write. See section 4.4.
    -- detail_score is the populated-field count over mergeable columns plus
    -- one bonus each for compensation, location, employment type, and
    -- publish_date. detail_bonus is length(description) / 1000, floored.
    detail_score INTEGER NOT NULL DEFAULT 0,
    detail_bonus INTEGER NOT NULL DEFAULT 0,

    status       TEXT NOT NULL DEFAULT 'active'
                 CHECK (status IN ('active', 'pending', 'superseded')),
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

-- Candidate-set lookup for the batch protocol. The duplicate block is keyed on
-- dedupe_key alone: published_epoch cannot join the index, because a NULL
-- operand makes the window comparison unexpressible in SQL and the index would
-- then be unusable for exactly the undated case section 4.3 allows.
CREATE INDEX idx_dedupe_status    ON job_postings(dedupe_key, status);

-- Winner selection within a block: detail_score DESC, detail_bonus DESC.
CREATE INDEX idx_dedupe_detail    ON job_postings(dedupe_key, detail_score DESC, detail_bonus DESC);

CREATE INDEX idx_status           ON job_postings(status) WHERE status IN ('active', 'pending');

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
INSERT INTO schema_meta VALUES ('schema_version', '2');
```

### Column choices

- **`stable_id` is `BLOB`**, holding the raw `Vector[Byte]` from
  `SourceAdapter.makeStableId`. It is `UNIQUE`, so the first writer wins.
- **`raw_text` is `BLOB`**, `description` is `TEXT`. `rawText` is opaque scraped
  content and may contain NUL bytes or unpaired surrogates, which SQLite `TEXT`
  mishandles. `description` is cleaned and searchable.
- **Every `String` field is `NOT NULL`.** Scala `String` cannot represent `NULL`.
  Any `Option[String]` added to the model requires a migration.
- **`published_epoch` is Unix epoch seconds**, not an ISO string. It is compared
  for range in Scala rather than SQL, per section 5, because the NULL disjunct
  section 4.3 requires has no SQL form. Conversion from
  `publishDate: Option[Instant]` happens in code, per principle 2.
- **`dedupe_key` is plain canonical text, not a hash**, so it can be read in the
  CLI and shows why two rows did not merge. Swap to `BLOB` with a SHA-256 if the
  text is undesirable. `UNIQUE` cannot go on `dedupe_key`, because the date
  window is fuzzy.
- **`detail_score` and `detail_bonus` are stored, not computed on read.** They
  are the fullest-wins measure of section 4.4, applied at write time in the
  batch protocol. Computing them on read would tie the winner definition to the
  column list with no version to track when that list changes.
- **`status` carries three values.** `active` rows are settled and live; `pending`
  rows are candidates inside an unresolved duplicate block; `superseded` rows are
  losers that are retained per principle 5. A batch that fails rolls back, so no
  row survives in `pending`.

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
  ADT-to-column mapping stays in one place per principle 2. The comparison
  itself runs in Scala rather than SQL; see section 5.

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

Consequences, all carried into the section 5 batch protocol:

- The window predicate is no longer a plain `ABS(a - b) <= :window`. It has to
  accept a match whenever either side is NULL, which the protocol achieves by
  applying no date filter in SQL at all and comparing per pair in Scala.
- The `published_epoch IS NOT NULL` guard the earlier `UPDATE` carried is gone.
  It suppressed exactly the case this decision allows.
- The `idx_dedupe ON (dedupe_key, published_epoch)` index is gone. `published_epoch`
  cannot serve NULL lookups usefully, so the index is now
  `(dedupe_key, status)` for the candidate set and
  `(dedupe_key, detail_score DESC, detail_bonus DESC)` for winner selection.

Two undated postings with the same company and title merging with each other is
intended. It is a wider merge than a dated pair gets, since a dated pair is
bounded by the window and an undated pair is not bounded at all. That is
acceptable: supplying sensible publication dates is the source adapter's
responsibility, not the cache's.

### 4.4 Winner selection: fullest wins (decided)

When two postings resolve as the same job, the copy carrying the most detail is
kept, and the merged row may also inherit fields from the loser. In the schema,
"most detail" is measured by a **detail score** stored per row and maintained on
write:

- **`detail_score`** — populated-field count over the mergeable columns, plus
  one bonus point for each of `compensation`, `location`, `employment type`, and
  `publish_date` that is defined. `company_*` is excluded: those columns are
  `NOT NULL` on every row, so they contribute nothing and would only inflate
  every score equally. `title`, `description`, and `job_post_url` are likewise
  excluded — they are always defined, and counting them would mask the fields
  that actually vary.
- **`detail_bonus`** — `length(description) / 1000`, floored. A tie-break that
  rewards a longer description without letting a 5000-character scrape artifact
  out-rank a genuinely fuller row.

Winner selection within a duplicate block is then a single ordering:

1. **`detail_score`**, descending.
2. **`detail_bonus`**, descending, as tie-break.
3. **Lowest `posting_id`**, as final tie-break, only to make the outcome
   deterministic when both rows are identical in detail.

Field count is primary because the goal is collecting the most detail across
sources; a longer description on an otherwise-empty row is usually a scrape
artifact, not more information about the job. The score is stored rather than
computed on read because fullest-wins is applied at write time, in the batch
protocol of section 5; a read-time computation would force a redefinition of
"fullest" every time the column list changes, with no version to track.

**Decided: per-field precedence within the merge.** Taking the best value per
field implies ordering every column, not just description length:

- **Never merged:** `stable_id` and `raw_text` describe the content of the row
  that produced them, so a winner keeping its own `raw_text` must keep its own
  `stable_id`. Likewise `source_id`, which identifies the producing source.
- **Accumulated, never overwritten:** `posting_sources` attribution rows are
  unioned across merged postings; `first_seen` keeps the earliest value;
  `last_seen` on `posting_sources` keeps the latest. The winner row's
  `published_epoch` keeps its own value when both sides are dated; a null side
  never overwrites a dated side, and a dated value never overwrites null.
- **Best-value-per-field:** `description` (longest), `title`, `job_post_url`,
  `attendance`, `job_type`/`contract_term`/`contract_units`,
  `comp_kind`/`comp_usd`/`comp_min_usd`/`comp_max_usd`,
  `location_kind`/payloads, `company_*`. A field is "defined" when its kind
  discriminates a non-null payload (e.g. `comp_kind = 'unlisted'` counts as
  defined, but the comp payload columns stay null). Where two rows both define a
  field with different values, the longer text wins for text fields and the more
  specific value wins for enums (`SalaryBounded` beats `Salary`, which beats
  `Unlisted`).
- **Decided: enum ordering within each merged field.** The specificity orders
  the variants each field can take:
  - Location: `Place` beats `Online` — a concrete city, jurisdiction, and
    country carry more detail than a bare URL. Within `Place`, the longer city
    wins and a named jurisdiction beats `NotApplicable`.
  - Employment type: `Contract` beats `FullTime` — it carries term payload;
    among contracts the longer term wins.
  - Compensation: `SalaryBounded` > `Salary` > `Unlisted`. `Wage` is an
    incomparable kind: it beats `Unlisted` but never displaces a salary, and a
    salary never displaces it.
  - Jurisdiction: a named jurisdiction beats `NotApplicable`; among named ones
    the longer name wins.
- **Caveat: `Wage` vs `Salary` precedence is deferred.** The two are not on the
  same scale — a lower hourly wage can be worth more annually than a lower
  salary — so specificity does not order them, and the implementation treats
    them as non-displacing in both directions. Whether that is the right
    behavior for real runs is unverified; it will be settled when actual data
    shows how the case behaves in use.

**Decided: where the merge executes.** The column-by-column merge runs in Scala,
not in a set-based `UPDATE`. A column-by-column merge needs a per-field ordering
that includes enum specificity, which has no clean SQL expression; the batch
protocol in section 5 is therefore insert-and-flag in SQL plus a read-resolve-
write-back step in Scala, still one transaction per batch and still set-based
over each duplicate block rather than read-modify-write per posting.

### 4.2 Open items

No open items remain. All items from the initial checkpoint are resolved:

| Item | Decision |
|---|---|
| Publish-date unit | Unix epoch **seconds**, column renamed `published_epoch`. See 4.1. |
| Undated postings | Allowed, and a null `publish_date` matches any dated row on the same `dedupe_key`. See 4.3. |
| Tie-break for winner selection | Fullest wins, measured by the stored `detail_score`/`detail_bonus` pair: score first, bonus second, lowest `posting_id` for determinism. See 4.4. |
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

**Decided: suffix matching is trailing-token only, punctuation-insensitive.**
A suffix is stripped only when it is the *last* word of the company name, and
punctuation around and inside the name is removed before matching, so "Acme,
Inc." and "Acme Inc." produce the same key. A name like "Cooperative Bank"
is untouched: `co` never matches anywhere but the final token, and "Cooperative"
is not `co`.

**Decided: the nine listed tokens are the whole contract.** No `incorporated`,
`corporation`, or `company` variants. The list is a fixed set under
`dedupe_key_version`; widening it is a rule change that bumps that version and
recomputes stored keys, not an implementation detail.

### Batch protocol

Single writer, so there is no lock contention. The concerns are throughput and
the order-dependence of resolution. One transaction per batch, set-based over
each duplicate block rather than read-modify-write per posting.

The protocol splits in two halves. The insert and flagging steps are pure SQL and
run set-based. The merge itself runs in Scala, because per-field precedence needs
an ordering that includes enum specificity (`SalaryBounded` beats `Salary` beats
`Unlisted`) and a longer-text rule for text fields, neither of which has a clean
SQL expression. Reading a duplicate block, merging it, and writing the winner
back is still set-based *per block*, not per posting.

```sql
BEGIN IMMEDIATE;

-- Exact-duplicate fast path. Same source re-emitting the same rawText.
INSERT INTO job_postings (
    stable_id, title, description, job_post_url, raw_text,
    attendance, job_type, contract_term, contract_units,
    comp_kind, comp_usd, comp_min_usd, comp_max_usd,
    location_kind, location_url, city, jur_kind, jur_name, country,
    company_name, company_business, company_website, company_country,
    source_id, dedupe_key, published_epoch, detail_score, detail_bonus,
    first_seen
) VALUES (?, ...) ON CONFLICT(stable_id) DO NOTHING;

-- Attribute every source that produced a posting.
INSERT INTO posting_sources (posting_id, source_id, last_seen)
SELECT posting_id, :source_id, :now FROM job_postings
WHERE stable_id IN (...) ON CONFLICT(posting_id, source_id)
DO UPDATE SET last_seen = MAX(last_seen, excluded.last_seen);

-- Flag every active row that shares a dedupe_key block with another active
-- row. This is the candidate set the Scala pass resolves; it does not decide
-- the winner.
UPDATE job_postings
SET status = 'pending'
WHERE status = 'active'
  AND posting_id IN (
    SELECT posting_id FROM job_postings a
    WHERE a.status = 'active'
      AND EXISTS (
        SELECT 1 FROM job_postings b
        WHERE b.dedupe_key = a.dedupe_key
          AND b.status = 'active'
          AND b.posting_id <> a.posting_id
      )
  );

COMMIT;
```

The Scala pass follows inside the same transaction, once per pending block:

1. Read the block's rows by `dedupe_key`, restricted to `status = 'active'` or
   `status = 'pending'`.
2. Order them by `detail_score DESC, detail_bonus DESC, posting_id ASC` and take
   the first row as the winner.
3. Apply per-field precedence from 4.4 onto the winner, inheriting best values
   from the losers. `stable_id`, `raw_text`, and `source_id` stay the winner's
   own.
4. `UPDATE` the winner with the merged values and its recomputed
   `detail_score`/`detail_bonus`, and set `status = 'active'`.
5. Set every loser to `status = 'superseded'` with `superseded_by` pointing at
   the winner.

Batch size in the 500–5000 range. Prepared statements bound per row; never
string concatenation. `:now` is the batch timestamp, bound once and reused for
the whole pass so `first_seen` and `last_seen` stay comparable across rows.

`:window` is deliberately **not** a parameter of this protocol. The duplicate
candidate set is every pair sharing a `dedupe_key`, with no date filter applied
in SQL at all. Per 4.3, a null `published_epoch` matches any dated row and two
undated rows match each other unbounded, so the window cannot be expressed as a
single range predicate. The window is applied in Scala, per pair, inside the
resolve pass:

- both dated: match when `ABS(a - b) <= :window`
- either side null: match unconditionally

Keeping the window in code means a run can use 2, 3, or 4 days and compare runs
without touching SQL, and it keeps the NULL disjunct in one place rather than
spreading it across the predicate.

**Decided: `pending` is a third `status` value.** Resolving a block requires
reading it, merging it, and writing the winner back, which is not expressible as
one set-based `UPDATE`. A row is `pending` while it is a candidate in an
unresolved block, and the pass leaves no row in that state: every pending row
ends the pass either `active` (as the winner) or `superseded` (as a loser).
A run that dies mid-transaction rolls back to `active`, so `pending` never
survives a failed batch.

**No date-based `UPDATE` at all.** The earlier statement's `ABS(...)` comparison
and its `published_epoch IS NOT NULL` guard are both removed. The guard suppressed
exactly the undated-match case 4.3 allows; the window comparison moved to Scala
for the same reason.

**Transitive chains.** Two rows can share a `dedupe_key` without being in the
same block, because the window is pairwise and not transitive: A and B may be 3
days apart, B and C 3 days apart, and A and C 6 days apart. Resolution is
therefore per-block rather than per-key, and a chain that straddles block
boundaries will not resolve exactly. Section 6's periodic re-resolution pass
stands as the remedy.

---

## 6. Caveats

- **Order dependence.** Resolved in 4.4: fullest wins, measured by the stored
  `detail_score`/`detail_bonus` pair, so resolution no longer depends on
  insertion order. The batch protocol in section 5 now orders on that pair with
  `posting_id` only as a determinism tie-break.
- **`detail_score` is a write-time value.** It is maintained on insert and on
  every merge. A column added to the mergeable set changes what "fullest" means
  for rows already stored, and their scores will be stale until their next
  merge. `dedupe_key_version` covers the key, not the score; a score recomputation
  pass belongs with the periodic re-resolution pass below rather than being
  tracked as its own version.
- **Transitive chains.** If A supersedes B and B supersedes C, C's winner is B,
  which is itself superseded. Fullest-wins does not by itself collapse this,
  since a row can be superseded while still carrying the most detail. The window
  is pairwise, so chains are per-block and a chain straddling block boundaries
  will not resolve exactly. The periodic re-resolution pass — the one that also
  recomputes stale `detail_score` values — is the remedy; it is listed in
  section 7 rather than specified further until a real run shows how often it
  is needed.
- **Undated postings.** Resolved in 4.3: a null `published_epoch` matches any
  dated row on the same `dedupe_key`, so undated postings dedupe cross-source
  rather than falling back to `stable_id` alone. The batch protocol in section 5
  applies no date filter in SQL and carries the window in Scala for this reason.
- **`pending` must not be left behind.** The resolve pass leaves no row in
  `pending`. A batch that fails rolls its transaction back, so `pending` is only
  observable inside a live batch. Any future path that writes `pending` outside
  the batch protocol must guarantee its own cleanup.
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

- The periodic re-resolution pass for transitive chains and stale
  `detail_score` values (section 6 caveat). Deferred until real runs show
  need; do not build speculatively.

### Resolved since the initial checkpoint

- The batch writer. Implemented as `jobseeker.dedupe.BatchWriter`:
  `writeBatch(postings, window)` drives section 5's SQL half — insert
  fast path with `ON CONFLICT(stable_id) DO NOTHING` bound per row,
  `posting_sources` upsert with `last_seen = MAX(last_seen,
  excluded.last_seen)`, flag-pending `UPDATE` — then calls
  `Resolver.resolveBlockOn` per touched `dedupe_key`. The whole batch is
  one transaction: a single `DB.usingConnection` whose commit/rollback
  the manager owns; an empty batch is a no-op that never touches the
  connection actor. Postings are grouped by `source` internally; sources
  must be pre-registered, failing with `UnknownSourceTag(tag)`. `:now`
  is SQLite's own `datetime('now')` format — `YYYY-MM-DD HH:MM:SS`, UTC
  — bound once per pass, so writer timestamps and schema defaults sort
  lexicographically identically. `BatchWriterSuite`
  covers the documented behaviors against isolated in-memory databases.
- The resolve pass's connection-passing variant. `Resolver.resolveBlockOn(conn,
  dedupeKey, window)` runs the block's statements on a caller-supplied
  connection inside the caller's transaction; `resolveBlock` delegates
  to it inside its own `usingConnection`, keeping one code path. Covered
  by `ResolverSuite`.

- The resolve pass. Implemented as `jobseeker.dedupe.Resolver`, the first
  DB-touching object: statements are written per-user here, not behind a
  cache class (section 1). `resolveBlock(dedupeKey, window)` reads the
  block by `dedupe_key` restricted to `active`/`pending`, ordered by
  `detail_score DESC, detail_bonus DESC, posting_id ASC`, splits the tail
  per pair through `WindowComparison`, merges through `Merger.mergeCached`,
  writes the winner back `active` with recomputed cache fields, and sets
  losers `superseded` with `superseded_by`; rows outside the window stay
  `active`. Runs inside `DB.usingConnection`, so the transaction scope is
  the batch's — no Anorm `withTransaction`. `ResolverSuite` covers the
  documented behaviors against isolated in-memory databases.

- The window comparison. Implemented as `jobseeker.dedupe.WindowComparison`,
  a pure object exposing `matches(aEpoch, bEpoch, window)`: both sides dated
  matches when `ABS(a - b) <= window` (seconds against `window` days × 86400),
  either side null matches unconditionally per 4.3. `window` is a parameter
  in days so runs use 2, 3, or 4 without touching SQL. `WindowComparisonSuite`
  covers the documented behaviors.
- `init()`. Implemented against the section 4.5 verification strategy: two
  parts (schema/version check, then contents check), failing with
  `DB.MismatchingSchemaVersion(foundVersion)` or `DB.NotOurDatabase(databaseFile)`
  as failed `Future`s. `DB.currentSchemaVersion` and `DB.schemaScript` are the
  single sources of truth. `DBSuite` covers the documented behaviors against
  isolated in-memory databases.

- JDBC driver dependency. `build.mill` now declares `org.xerial:sqlite-jdbc:3.55.0`
  and `org.playframework.anorm::anorm:3.1.0`. This item is closed.
- The `dedupe_key` normalization function. Implemented as
  `jobseeker.dedupe.DedupeKey`, a pure object exposing `apply(JobPosting)` and
  `apply(companyName, title)` plus `version` and `Separator`. `DedupeKeySuite`
  covers the documented behaviors.
- The row codec. Implemented as `jobseeker.persistence.PostingCodec`, a pure
  object mapping `JobPosting` onto `Row` column values and back through
  `RowValues`/`CachedRow` into `JobPosting`/`CachedPosting`. `CachedPosting`
  carries the cache-only fields (`status`, `supersededBy`, `dedupeKey`,
  `publishedEpoch`, `detailScore`, `detailBonus`, `postingId`) that the resolve
  pass needs but `JobPosting` does not. Unknown tokens fail with
  `UnknownToken` and demanded-but-null payloads with `MissingPayload` rather
  than defaulting. `PostingCodecSuite` covers the token mapping both directions
  and round-trips through a real in-memory database via `DB.init()`.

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
   `(SELECT value FROM schema_meta WHERE key = "schema_version") = "2"` —
   do nothing; the schema is known and up-to-date.
2. `schema_meta` does not exist — continue to part 2.
3. The `schema_version` value is anything other than `"2"` — fail with
   `MismatchingSchemaVersion(<found version number>)`.

**Part 2 — check the database contents:**

1. The database is new, or contains no schema — apply the schema script in
   `jobseeker/resources/schema_2.sql`.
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

Applying `schema_2.sql` to a new database can itself throw — a corrupt or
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

In code, the expected version and the script name are single sources of truth on
`DB`: `currentSchemaVersion` and `schemaScript`. `init()` compares against the
former and reads the latter, and the script is renamed with every bump, so the
version the code expects and the DDL it applies cannot disagree within a single
edit.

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
| 2026-12-23 | Section 5 batch protocol reworked against decisions 4.1, 4.3, and 4.4: the stale `posted_day` statement is replaced by an insert-and-flag SQL pass plus a Scala resolve pass. All four recorded staleness items are closed |
| 2026-12-23 | Decided: the date window moves out of SQL into Scala, since 4.3's NULL disjunct has no single-predicate SQL form and a null side matches unconditionally |
| 2026-12-23 | Decided: `status` gains a third value `pending` for rows inside an unresolved duplicate block; the resolve pass leaves no row in that state |
| 2026-12-23 | Section 4.4: "fullest" settled as a stored `detail_score`/`detail_bonus` pair maintained on write, with `company_*` and always-defined text columns excluded from the count |
| 2026-12-23 | Decided: the column-by-column merge executes in Scala rather than a set-based `UPDATE`, because enum specificity has no clean SQL expression |
| 2026-12-23 | Schema: `detail_score`/`detail_bonus` columns added; `idx_dedupe` replaced by `idx_dedupe_status` and `idx_dedupe_detail`, since `published_epoch` cannot serve the undated case |
| 2026-12-23 | `schema_version` bumped to 2 for the column and CHECK changes; `dedupe_key_version` stays at 1 |
| 2026-12-23 | Section 6: `detail_score` staleness recorded as a caveat; chains caveat reworded to per-block resolution |
| 2026-12-23 | Section 7 refreshed: score computation, window comparison, resolve pass, and transaction scope listed as remaining work |
| 2026-12-23 | `jobseeker/resources/schema_1.sql` renamed to `schema_2.sql` and updated with the version 2 DDL: `detail_score`/`detail_bonus`, the `pending` status value, and the reworked dedupe indexes |
| 2026-12-23 | `DB` gained `currentSchemaVersion` and `schemaScript` as the single sources of truth for the expected version and the script name; `init()` compares and reads through them instead of hardcoding |
| 2026-12-23 | `DBSuite` init() tests now assert against `DB.currentSchemaVersion` and derive a foreign version from it, so they survive the next bump |
| 2026-12-23 | `docs/ANORM.md` script references updated to `schema_2.sql` and `DB.schemaScript` |
| 2026-12-23 | Section 5: decided — corporate suffix matching is trailing-token only and punctuation-insensitive; the nine listed tokens are the whole contract, and widening them is a `dedupe_key_version` bump |
| 2026-12-23 | `jobseeker.dedupe.DedupeKey` implemented per section 5: NFKC, lowercase, trailing-suffix strip, whitespace collapse, `\u001f` join; exposes `version` matching the `dedupe_key_version` seed. `DedupeKeySuite` covers the documented behaviors |
| 2026-12-23 | `jobseeker.persistence.PostingCodec` implemented: token mapping both directions per principles 1 and 2, `Row`/`RowValues`/`CachedRow` column structures, `CachedPosting` carrying the cache-only fields for the resolve pass, `detail_score`/`detail_bonus` computed per 4.4, `UnknownToken`/`MissingPayload` failure cases. `PostingCodecSuite` covers the mapping and round-trips through `DB.init()`; the UTF-8 unpaired-surrogate caveat is recorded in the codec's Scaladoc |
| 2026-12-23 | `PostingCodec` gained Anorm `RowParser`s — `rowParser` and `cachedRowParser` — so row reads go through Anorm instead of raw JDBC. Section 2b corrected: the row *codec* machinery (macros, `GeneratedMapping`) stays unused, but `RowParser` is adopted. Parsers read positionally through the row's public `asList`; `ColumnTypeMismatch` added for wrong-type columns |
| 2026-12-23 | Decided: enum ordering within each merged field — `Place` beats `Online`; `Contract` beats `FullTime`; `SalaryBounded` > `Salary` > `Unlisted` with `Wage` incomparable to salaries; named jurisdiction beats `NotApplicable` |
| 2026-12-23 | `jobseeker.dedupe.Merger` implemented per section 4.4: `merge(winner, losers)` applies the per-field precedence in Scala; `mergeCached` additionally recomputes `dedupe_key`, `published_epoch`, and `detail_score`/`detail_bonus` through `DedupeKey`/`PostingCodec`. `MergerSuite` covers the documented behaviors, including the enum orderings decided above |
| 2026-12-23 | Section 4.4: `Wage` vs `Salary` precedence flagged as a deferred caveat — the two are not on the same scale, so specificity does not order them; the implementation treats them as non-displacing until real runs show the case in use |
| 2026-12-23 | `DB.init()` implemented per section 4.5: two-part verification (schema/version check, then contents check via `PRAGMA page_count`), failing with `MismatchingSchemaVersion`/`NotOurDatabase` as failed `Future`s; `DBSuite` covers the documented behaviors. Sections 1 and 7 refreshed to move `init()` out of the stub/remaining-work lists |
| 2026-12-23 | `jobseeker.dedupe.WindowComparison` implemented per section 5: `matches(aEpoch, bEpoch, window)` — dated pairs compare `ABS(a - b) <= window` days in epoch seconds, a null side matches unconditionally per 4.3; `window` stays a per-run parameter in days. `WindowComparisonSuite` written against the stub, then green; section 7 refreshed |
| 2026-12-23 | `jobseeker.dedupe.Resolver` implemented per section 5's Scala half: `resolveBlock(dedupeKey, window)` reads the block through `cachedRowParser`, orders fullest-wins, splits the tail per pair through `WindowComparison`, merges through `Merger.mergeCached`, writes the winner back `active` with recomputed cache fields, supersedes losers with `superseded_by`, and leaves out-of-window rows `active`. First DB-touching object: statements per-user, inside `DB.usingConnection`, no `withTransaction`. `ResolverSuite` covers the documented behaviors against isolated in-memory databases; section 7 refreshed |
| 2026-12-23 | Decided: the batch writer's transaction scope is one `DB.usingConnection` wrapping the whole batch — the manager's commit/rollback *is* the batch's; `Resolver` gained `resolveBlockOn(conn, key, window)`, the connection-passing variant the batch's resolve step uses, with `resolveBlock` delegating to it |
| 2026-12-23 | Decided: `writeBatch(postings, window)` accepts the batch and groups by `source` internally; `:now` is bound once per pass; sources must be pre-registered, failing with `UnknownSourceTag(tag)` |
| 2026-12-23 | Decided and implemented: `:now` uses SQLite's own `datetime('now')` format (`YYYY-MM-DD HH:MM:SS`, UTC), replacing the earlier ISO-8601 `T`-separator choice. `MAX(last_seen, ...)` and time-based lookups compare these strings lexicographically, so writer values and schema defaults must sort identically; the `T`-separator caveat is closed. `BatchWriterSuite` covers the format and the MAX behavior against planted default-format timestamps |
| 2026-12-23 | `jobseeker.dedupe.BatchWriter` implemented per section 5's SQL half: insert fast path with `ON CONFLICT(stable_id) DO NOTHING` bound per row, `posting_sources` upsert with `last_seen = MAX(...)`, flag-pending `UPDATE`, then `resolveBlockOn` per touched key — one transaction per batch. `BatchWriterSuite` covers the documented behaviors against isolated in-memory databases |
| 2026-12-23 | Noted: `:now`'s `T` separator sorts after `datetime('now')`'s space separator lexicographically, so `MAX(last_seen, ...)` favors writer timestamps over schema defaults; recorded as a caveat in the writer's Scaladoc and the handoff facts |
| 2026-12-23 | `:now` retyped to `datetime('now')` format per the row above: the caveat is closed, writer and default timestamps sort identically |
| 2026-12-23 | Noted: SQLite's `hex()` renders BLOBs as bare uppercase hex, so the attribution `IN` list uses quoted bare-hex literals matched against `hex(stable_id)` |
| 2026-12-25 | Dedupe design consolidated into `docs/DEDUPLICATION.md` (the design of record); `docs/HANDOFF_DEDUPE.md` deleted, its settled decisions and durable facts absorbed there. This document keeps the schema DDL, persistence-layer selection, and `init()` verification; sections 4–5 remain the source for the rules summarized in the new doc |
