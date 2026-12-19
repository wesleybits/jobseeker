# Cache Schema Design — scala-jobseeker

Status: **Design / Draft**
Last updated: **2026-12-18**
Owner: wesle

Design notes for the durable cache: a SQLite database that stores `JobPosting`
values losslessly, deduplicates across sources, and stays portable as a single
file. This document is a checkpoint for the design work, not an implemented
schema. Nothing here is wired into `build.mill` yet.

---

## 1. Context

- The cache replaces the run-directory file tree as durable state. This
  supersedes D-005 ("Stateless MVP; run directories are the only
  persistence") and partially reverses D-007 (JDBC deferred) for cache purposes
  only.
- `jobseeker.core.CacheConfig` already exists:
  `case class CacheConfig(databaseFile: String)`, exposing
  `jdbcPath = s"jdbc:sqlite:${databaseFile}"`.
- All database access goes through a single actor. There are no concurrent
  readers or writers. Some operations are inherently batched for throughput.
- Motivation for SQLite over a file tree: one portable file instead of a large
  directory tree, and better query flexibility over postings.

### Canonical types being stored

From `jobseeker/src/core`:

| Type | Shape |
|---|---|
| `JobPosting` | `attendance`, `compensation`, `description`, `hiringCompany`, `jobType`, `location`, `rawText`, `source`, `stableId`, `title`, `jobPostUrl` |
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
           (kind IN ('adzuna', 'remotely') AND address IS NULL AND url IS NULL)
        OR (kind = 'email'                 AND address IS NOT NULL AND url IS NULL)
        OR (kind = 'rss'                   AND address IS NULL     AND url IS NOT NULL)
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
    CHECK (
           (job_type = 'fulltime' AND contract_term IS NULL AND contract_units IS NULL)
        OR (job_type = 'contract' AND contract_term IS NOT NULL AND contract_units IS NOT NULL)
    ),

    -- Compensation: Unlisted | Wage(usd) | Salary(usd) | SalaryBounded(min, max)
    comp_kind    TEXT NOT NULL CHECK (comp_kind IN ('unlisted', 'wage', 'salary', 'bounded')),
    comp_usd     INTEGER,
    comp_min_usd INTEGER,
    comp_max_usd INTEGER,
    CHECK (
           (comp_kind = 'unlisted'          AND comp_usd IS NULL AND comp_min_usd IS NULL AND comp_max_usd IS NULL)
        OR (comp_kind IN ('wage', 'salary') AND comp_usd IS NOT NULL AND comp_min_usd IS NULL AND comp_max_usd IS NULL)
        OR (comp_kind = 'bounded'           AND comp_usd IS NULL AND comp_min_usd IS NOT NULL AND comp_max_usd IS NOT NULL)
    ),
    CHECK (comp_min_usd IS NULL OR comp_max_usd IS NULL OR comp_min_usd <= comp_max_usd),

    -- Location: Online(url) | Place(city, federalJurisdiction, country)
    location_kind TEXT NOT NULL CHECK (location_kind IN ('online', 'place')),
    location_url  TEXT,
    city          TEXT,
    jur_kind      TEXT CHECK (jur_kind IN ('not_applicable', 'state', 'territory', 'province', 'country')),
    jur_name      TEXT,
    country       TEXT CHECK (country IN ('us', 'uk', 'ca')),
    CHECK (
           (location_kind = 'online' AND location_url IS NOT NULL
                                  AND city IS NULL AND jur_kind IS NULL AND jur_name IS NULL AND country IS NULL)
        OR (location_kind = 'place'  AND location_url IS NULL
                                  AND city IS NOT NULL AND jur_kind IS NOT NULL AND country IS NOT NULL)
    ),
    CHECK (
           jur_kind IS NULL
        OR (jur_kind = 'not_applicable'                                   AND jur_name IS NULL)
        OR (jur_kind IN ('state', 'territory', 'province', 'country')     AND jur_name IS NOT NULL)
    ),

    -- Company, inlined. No identity key exists in the model yet.
    company_name     TEXT NOT NULL,
    company_business TEXT NOT NULL,
    company_website  TEXT NOT NULL,
    company_country  TEXT NOT NULL CHECK (company_country IN ('us', 'uk', 'ca')),

    -- Dedupe fields
    dedupe_key   TEXT NOT NULL,  -- canonical company + title, computed in code
    posted_day   INTEGER,        -- days since Unix epoch, UTC; NULL if unknown
    status       TEXT NOT NULL DEFAULT 'active'
                 CHECK (status IN ('active', 'superseded')),
    superseded_by INTEGER REFERENCES job_postings(posting_id),

    source_id  INTEGER NOT NULL REFERENCES sources(source_id),
    first_seen TEXT NOT NULL DEFAULT (datetime('now')),

    UNIQUE (stable_id)
);

CREATE INDEX idx_postings_source  ON job_postings(source_id);
CREATE INDEX idx_postings_country ON job_postings(country);
CREATE INDEX idx_postings_attend  ON job_postings(attendance);
CREATE INDEX idx_postings_title   ON job_postings(title);
CREATE INDEX idx_postings_company ON job_postings(company_name);
CREATE INDEX idx_dedupe           ON job_postings(dedupe_key, posted_day);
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
CREATE TABLE schema_meta (
    key   TEXT PRIMARY KEY,
    value TEXT NOT NULL
);

INSERT INTO schema_meta VALUES ('dedupe_key_version', '1');
```

### Column choices

- **`stable_id` is `BLOB`**, holding the raw `Vector[Byte]` from
  `SourceAdapter.makeStableId`. It is `UNIQUE`, so the first writer wins.
- **`raw_text` is `BLOB`**, `description` is `TEXT`. `rawText` is opaque scraped
  content and may contain NUL bytes or unpaired surrogates, which SQLite `TEXT`
  mishandles. `description` is cleaned and searchable.
- **Every `String` field is `NOT NULL`.** Scala `String` cannot represent `NULL`.
  Any `Option[String]` added to the model requires a migration.
- **`posted_day` is an integer day count**, not an ISO string. It is indexable
  for range scans and supports `ABS(a - b) <= :window` directly.
- **`dedupe_key` is plain canonical text, not a hash**, so it can be read in the
  CLI and shows why two rows did not merge. Swap to `BLOB` with a SHA-256 if the
  text is undesirable. `UNIQUE` cannot go on `dedupe_key`, because the date
  window is fuzzy.

---

## 4. Model changes required

### 4.1 Publish date (defined, pending design consideration)

`publishDate` now exists on `JobPosting` as `Option[String]`, documented as an
ISO-8601 style datetime of publication: the email's receive date for the Email
source, the stream entry date for RSS, and the best-fit field available for API
sources. `None` when nothing applies.

Both existing adapters map onto it: `Remotely` converts its Unix-seconds
`pubDate` via `Instant.ofEpochSecond`, and `Adzuna` carries its `created`
timestamp through.

**Flagged for the next design pass.** This is a note, not a decision. The
`posted_day` column in section 3 was designed against an assumed date shape,
and `publishDate` as `Option[String]` has not been reconciled with it — an
ISO string is not directly comparable by the `ABS(a - b) <= :window` rule the
batch protocol relies on.

**Decided:** normalize to a Unix epoch timestamp, or null, since null is
allowed. This replaces the earlier `posted_day` integer-day design. The
column should be named and typed for epoch seconds, and the window comparison
works on seconds rather than days. Converting from `publishDate: Option[String]`
to epoch seconds happens in code, so the ADT-to-column mapping stays in one
place per principle 2.

Open: whether the column holds epoch seconds or milliseconds, and whether the
`posted_day` name in section 3 should be renamed to reflect the unit.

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
- A `posted_day IS NOT NULL AND EXISTS (...)` guard currently on that statement
  would suppress exactly the case this decision allows, so it must go.
- The `idx_dedupe ON (dedupe_key, posted_day)` index is less useful for NULL
  `posted_day` lookups than for dated ones. Worth checking whether a partial
  index is needed once the predicate is settled.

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

Open for the design pass:

- **How "most detail" is measured.** A field-count over a longer-description
  comparison can disagree, since one row may have more fields defined and the
  other a much longer body. Needs a single ordered rule or a documented
  precedence.
- **Per-field precedence within the merge.** Taking the best value per field
  implies ordering every column, not just description length. Some columns
  should not merge at all: `stable_id` and `raw_text` describe the content of
  the row that produced them, so a winner keeping its own `raw_text` must keep
  its own `stable_id`. `source_id` and `posting_sources` attribution should
  accumulate rather than be overwritten.

### 4.2 Open items

| Item | Options | Notes |
|---|---|---|
| Seniority tokens in `dedupe_key` | strip or preserve | See section 5. Product decision, not cleanup. |
| Currency | keep `usd`-only `Int`, or add a currency column | `Compensation` is USD-denominated by contract today. `MVP.md` section 6 specifies a `CompRange` with currency, period, equity, which is a different shape. |

Resolved since the initial checkpoint:

| Item | Decision |
|---|---|
| Undated postings | Allowed, and a null `publish_date` is treated as matching any dated row. See 4.3. |
| Tie-break for winner selection | Fullest wins: keep whichever copy carries the most detail. See 4.4. |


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
    source_id, dedupe_key, posted_day, first_seen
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
uses `posted_day` integer days rather than epoch timestamps, `ORDER BY
w.posting_id` rather than fullest-wins, and a `posted_day IS NOT NULL` guard
that suppresses the undated-match case from 4.3. Reworking it is held until the
intended usage of the database is settled, since it is hard to discuss update
semantics before the read and write patterns are known.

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
- **Undated postings.** Resolved in 4.3: a null `posted_day` matches any dated
  row on the same `dedupe_key`, so undated postings dedupe cross-source rather
  than falling back to `stable_id` alone. The batch statement in section 5 has
  not been updated for this yet; its NULL guard suppresses the case.
- **`page_size` must be set before any table exists.** It cannot change later
  without a `VACUUM`.
- **Journal mode is `DELETE`, not `WAL`.** A single-writer actor could safely
  use WAL for throughput, but WAL writes `-wal` and `-shm` sidecars, and copying
  only the `.db` loses uncommitted frames. That contradicts the portability
  reason for choosing SQLite. If WAL is adopted anyway, the actor needs
  `PRAGMA wal_checkpoint(TRUNCATE)` on shutdown.
- **`MVP.md` is out of sync.** Section 1 lists "no database, no durable state"
  and "Filesystem artifacts per run"; acceptance criteria include "No database
  or live IMAP is required"; and T-48 specifies dedupe by source posting id,
  then normalized URL, then company+title+location. All of that now conflicts
  with this design. `MVP.md` needs a decisions-log entry and a changelog row.

---

## 7. Not yet done

- Row codec mapping `JobPosting` to and from these columns, using the token
  mapping.
- The `dedupe_key` normalization function.
- The cache actor itself.
- JDBC driver dependency. `build.mill` currently declares only
  `com.lihaoyi::requests:0.9.2` and `com.lihaoyi::upickle:4.4.3`; no SQLite
  driver is present. The build spec is user-managed, so this needs the owner to
  add it.
- Migration strategy for the `dedupe_key_version` recomputation path.
- Fixture and test plan. The cache actor is I/O, so tests need an in-memory or
  temp-file SQLite database to stay isolated; that is achievable without
  external fixtures.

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
