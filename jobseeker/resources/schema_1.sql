-- Cache schema for scala-jobseeker.
-- Design of record: docs/CACHE_SCHEMA.md (section 3).
--
-- Note: PRAGMA page_size only takes effect if set before any table exists.
-- PRAGMA journal_mode is persistent, so it survives reconnects, while
-- page_size does not, which is why it must lead this file.

PRAGMA page_size = 8192;
PRAGMA foreign_keys = ON;
PRAGMA journal_mode = DELETE;

-- SourceTag variants: adzuna, remotely, email with address, rss with url.
-- Storage tokens are decoupled from Scala case names (design principle 2).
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
-- Location's nested Jurisdiction flattened into discriminator and payload
-- columns. A JobPosting is reconstructible from one row, so the read path
-- needs no joins.
CREATE TABLE job_postings (
  posting_id INTEGER PRIMARY KEY,

  -- Vector[Byte], SHA-256 from SourceAdapter.makeStableId.
  -- Use hex(stable_id) in the CLI to eyeball it.
  stable_id BLOB NOT NULL CHECK (length(stable_id) = 32),

  title        TEXT NOT NULL,
  description  TEXT NOT NULL,
  job_post_url TEXT NOT NULL,

  -- rawText is opaque scraped content and may contain NUL bytes, so it
  -- stays BLOB rather than TEXT.
  raw_text BLOB NOT NULL,

  -- Attendance variants: onsite, hybrid, remote.
  attendance TEXT NOT NULL CHECK (attendance IN ('onsite', 'hybrid', 'remote')),

  -- JobType variants: fulltime, or contract with term duration and units.
  job_type       TEXT NOT NULL CHECK (job_type IN ('fulltime', 'contract')),
  contract_term  INTEGER,
  contract_units TEXT CHECK (contract_units IN ('days', 'weeks', 'months', 'years')),

  -- Compensation variants: unlisted, wage, salary, salary-bounded with
  -- min and max.
  -- USD-denominated by contract. A currency column arrives with a migration
  -- only if the model grows one.
  comp_kind    TEXT NOT NULL CHECK (comp_kind IN ('unlisted', 'wage', 'salary', 'bounded')),
  comp_usd     INTEGER,
  comp_min_usd INTEGER,
  comp_max_usd INTEGER,

  -- Location variants: online with url, or place with city, jurisdiction,
  -- and country.
  -- Jurisdiction variants: not_applicable, state, territory, province,
  -- country.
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

  -- Dedupe fields. dedupe_key is canonical company and title, computed in
  -- Scala (design principle 3). published_epoch is Unix epoch seconds from
  -- JobPosting.publishDate.getEpochSecond, NULL when no date applies.
  -- Undated rows are allowed and match any dated row on the same dedupe_key.
  dedupe_key      TEXT NOT NULL,
  published_epoch INTEGER,
  status          TEXT NOT NULL DEFAULT 'active'
                  CHECK (status IN ('active', 'superseded')),
  superseded_by   INTEGER REFERENCES job_postings(posting_id),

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
  CHECK (comp_min_usd IS NULL
    OR comp_max_usd IS NULL
    OR comp_min_usd <= comp_max_usd),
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

  -- Exact dedupe within a source. Cross-source dedupe is the fuzzy rule.
  UNIQUE (stable_id)
);

CREATE INDEX idx_postings_source ON job_postings(source_id);
CREATE INDEX idx_postings_country ON job_postings(country);
CREATE INDEX idx_postings_attend ON job_postings(attendance);
CREATE INDEX idx_postings_title ON job_postings(title);
CREATE INDEX idx_postings_company ON job_postings(company_name);
CREATE INDEX idx_dedupe ON job_postings(dedupe_key, published_epoch);
CREATE INDEX idx_status ON job_postings(status) WHERE status = 'active';

-- Every source that produced a given posting. Enables cross-source attribution
-- without collapsing rows. Attribution accumulates on merge (design 4.4).
-- Nothing is deleted on dedupe (design principle 5).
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
INSERT INTO schema_meta VALUES ('schema_version', '1')
