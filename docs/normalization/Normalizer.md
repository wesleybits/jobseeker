# Design — Normalizer

Status: **Implemented**
Last updated: **2026-12-23**
Owner: wesle

Design document for `jobseeker.normalization.Normalizer`. The Normalizer
sits between extraction and dedupe in the pipeline:

```
SourceAdapter -> Raws -> Extracted -> Normalized -> Deduplicated -> Scored -> Report
```
```

It cleans up postings and discards the ones that make no sense. It is **not**
the deduplicator — that is a separate, later stage. See
`docs/CACHE_SCHEMA.md` section 5 for dedupe rules.

This document is a guideline, not a strict standard, per the convention in
`docs/MVP.md`.
```

---

## 1. Shape

`Normalizer` is a stateless utility object. It takes no database handle and
holds no state; its work is pure. Caching and de-duplication belong to the
dedupe stage, not here.

```scala
object Normalizer:
  def normalize(extracted: Extracted): Normalized
```

The normalizer operates on the progress types: it takes the extract stage's
`Extracted` and returns the `Normalized`. Postings that pass every rule come
out cleaned in `Normalized.postings`; postings rejected by the publish-date
check come out as `Rejected` pairs in `Normalized.rejected`, linking each
rejected posting to the reason it was taken out of the pipeline. The reason
is a plain `String` for now — easy to produce — but the linkage is the point:
which posting, and why.

Per the accounting principle in `docs/MVP.md` section 2, the extraction
failures carried in the `Extracted` ride forward into `Normalized.failures`,
joining the normalization rejections. The normalizer doesn't interpret them;
it passes them along so the `Report` can account for everything the pipeline
saw.

### Pipeline progress types

The pipeline stages are represented by the progress types defined in
`jobseeker/src/core/PipelineWrappers.scala`: `Raws`, `Extracted`, `Normalized`,
`Deduplicated`, `Scored`, and `Report`. The Normalizer's stage output is
`Normalized`, implemented against these types. The remaining stage shapes are
placeholders until those stages are implemented; source adapters will be
refactored onto these types afterward.

---

## 2. Rules

### 2.1 Publish-date filter

- A posting whose `publishDate` is populated and lies **in the future** is
  invalid and rejected, recorded as a `Rejected` pair with the reason. The
  field's definition guarantees it names a moment the post appeared, so a
  future date is a data flaw.
- A posting with `publishDate = None` **passes**. Missing publication dates
  are not errors; the source data is noisy. The dedupe stage is relied on to
  populate the date for postings seen before with a date on record.

### 2.2 HTML stripping

All markup is removed from `title`, `hiringCompany.name`, and `description`.
HTML shows up most often in `description` for both Adzuna and Remotely, but
Adzuna also allows markup in titles and company names, so every field where
it could reasonably hide gets scrubbed.

**`rawText` is never touched.** It is the literal encoded data received from
the source, and exists for debugging extraction and for the `stableId` hash.
Modifying it would break the stability/reversibility invariants documented
in `docs/MVP.md` section 6 and `docs/CACHE_SCHEMA.md` principle 5.

**Library: JSoup** (`org.jsoup`). It was chosen for its familiar CSS-locator
API and easy text extraction. Tag removal uses its whole-text extraction so
markup, scripts, and styles never leak into the cleaned strings. The
implementation scrubs with `Jsoup.clean(html, new Safelist())`: an empty
`Safelist` permits no tags, so the output is markup-free text.

### 2.3 Title-case normalization

`title` and `hiringCompany.name` are normalized to title-case, defined here
as **book-title casing**: every space-delimited word is capitalized.

- Superfluous whitespace is removed (collapsed/trimmed) as part of the
  cleanup.
- Each word is lowercased before its head is raised, so all-caps and
  mixed-case input both normalize to book-title casing ("DEVELOPER" becomes
  "Developer", not left as-is).
- Seniority tokens are preserved as words ("Senior Developer", "Principal
  Developer" remain distinct jobs), since they carry meaning for scoring.
- This casing is for reporting and display, and also produces strings
  consistent enough to serve as *imperfect* discriminator inputs for the
  dedupe stage. `Company` has no identity key (see `docs/CACHE_SCHEMA.md`
  principle 4); the normalized name is a better dedupe input than the raw
  free-form one, but no stronger claim is made.

---

## 3. What the Normalizer is not

- **Not the deduplicator.** Dedupe is specified in `docs/CACHE_SCHEMA.md`
  section 5 and runs after normalization.
- **Not a persistence participant.** No `DB` parameter, no statements. The
  `jobseeker.persistence` package is connection handling only.
- **Not a hard filter.** Deterministic filtering is handled by the source
  adapters, before any LLM call (`docs/MVP.md` sections 1 and 8). The
  Normalizer only removes noise and obviously nonsensical data.

---

## 4. Implementation status

Implemented in `jobseeker/src/normalization/Normalizer.scala` as of
2026-12-23, following the rules above. `NormalizerSuite`
(`jobseeker/test/src/NormalizerSuite.scala`) covers the documented behaviors:
the publish-date filter, HTML stripping including script/style non-leakage,
the `rawText` untouched invariant, book-title casing with whitespace
collapsing, and the accounting principle (extraction failures riding forward
alongside rejections). The tests are based solely on documented behaviors,
not implementation specifics, and run fully isolated — no fixtures needed,
since the normalizer is pure.
