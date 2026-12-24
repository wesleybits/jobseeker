import utest.*

import jobseeker.dedupe.WindowComparison

/** Tests for `WindowComparison`, written against its Scaladoc and the
  * pairwise match rule documented in `docs/CACHE_SCHEMA.md` sections 4.3,
  * 4.1, and 5.
  *
  * The comparison is a pure operation — no database involved — so every
  * test is fully isolated. The unit is Unix epoch seconds, per design 4.1;
  * the window parameter is expressed in days, per section 5.
  */
object WindowComparisonSuite extends TestSuite:
  val tests = Tests:

    val day = 86400L

    // --- both dated: the window bounds the pair ---

    test("a dated pair within the window matches"):
      // ABS(a - b) <= window: two days apart is inside a 3-day window.
      assert(WindowComparison.matches(
        Some(1700000000),
        Some(1700000000 + 2 * day),
        window = 3))

    test("a dated pair exactly window days apart matches"):
      // The bound is inclusive: ABS(a - b) <= window, so exactly window
      // days apart is still a match.
      assert(WindowComparison.matches(
        Some(1700000000),
        Some(1700000000 + 3 * day),
        window = 3))

    test("a dated pair beyond the window does not match"):
      // One second past the bound is not a match.
      assert(!WindowComparison.matches(
        Some(1700000000),
        Some(1700000000 + 3 * day + 1),
        window = 3))

    test("the window comparison is symmetric"):
      // ABS(a - b) does not depend on which side is a and which is b, so
      // swapping the sides never changes the answer.
      val a = Some(1700000000L + 2 * day)
      val b = Some(1700000000L)
      assert(WindowComparison.matches(a, b, window = 3))
      assert(WindowComparison.matches(b, a, window = 3))
      val far = Some(1700000000L + 6 * day)
      assert(!WindowComparison.matches(a, far, window = 3))
      assert(!WindowComparison.matches(far, a, window = 3))

    test("identical epochs match for any window"):
      // Zero days apart is inside every window.
      assert(WindowComparison.matches(
        Some(1700000000),
        Some(1700000000),
        window = 0))

    // --- the window parameter varies per run ---

    test("the window parameter changes the answer per run"):
      // Runs use 2, 3, or 4 days; a pair 3 days apart matches under a
      // 3-day window and not under a 2-day one.
      val pair = (Some(1700000000L), Some(1700000000L + 3 * day))
      assert(WindowComparison.matches(pair._1, pair._2, window = 3))
      assert(!WindowComparison.matches(pair._1, pair._2, window = 2))
      assert(WindowComparison.matches(pair._1, pair._2, window = 4))

    // --- null side: unconditional match, per decision 4.3 ---

    test("a null side matches any dated row"):
      // An undated row matches a dated row on the same dedupe_key: when
      // company and title match but one row has a date and the other does
      // not, the pair counts as a repost of the other.
      assert(WindowComparison.matches(None, Some(1700000000), window = 2))
      assert(WindowComparison.matches(Some(1700000000), None, window = 2))

    test("a null side matches regardless of how old the dated row is"):
      // The null disjunct is unconditional — no distance bound applies
      // when either row is undated.
      assert(WindowComparison.matches(
        None,
        Some(1700000000 - 365 * 5 * day),
        window = 2))
      assert(WindowComparison.matches(
        Some(1700000000 + 365 * 5 * day),
        None,
        window = 2))

    test("two undated rows match each other unbounded"):
      // Both sides null: the pair matches unconditionally, even under the
      // tightest window.
      assert(WindowComparison.matches(None, None, window = 0))
      assert(WindowComparison.matches(None, None, window = 2))

    // --- negative epochs ---

    test("epochs before 1970 compare by absolute difference"):
      // The rule is ABS(a - b) <= window on epoch seconds; pre-epoch
      // timestamps stay comparable.
      assert(WindowComparison.matches(
        Some(-100 * day),
        Some(-100 * day + day),
        window = 3))
      assert(!WindowComparison.matches(
        Some(-100 * day),
        Some(0),
        window = 3))