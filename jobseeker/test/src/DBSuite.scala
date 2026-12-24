package jobseeker.persistence

import utest.*

import jobseeker.core.CacheConfig

import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration.*
import java.util.concurrent.Executors

/** Tests for `DB`, written against its inline Scaladoc rather than its
  * implementation. Every test runs against its own in-memory SQLite database,
  * so the suite is fully isolated and needs no external fixtures.
  */
object DBSuite extends TestSuite:
  val Timeout = 10.seconds
  given ExecutionContext = ExecutionContext.fromExecutor(Executors.newFixedThreadPool(4))

  // Per-test isolation: each test gets its own private `:memory:` database
  // via CacheConfig's default. The connection returned by freshDb is the
  // managed connection itself, collected through `usingConnection` — it has
  // already been verified to work, so the helpers can observe through it.
  //
  // IMPORTANT: await every database operation before calling any observation
  // helper. SQLite connections do not handle multiple simultaneous
  // operations well, and the helpers run synchronously on the same
  // connection the manager is using.
  def freshDb(): (java.sql.Connection, DB) =
    val db = DB(CacheConfig()) // use private :memory: DB for tests
    await(db.usingConnection(conn => (conn, db)))

  def await[A](f: Future[A]): A = Await.result(f, Timeout)

  // --- observation helpers ---
  // Observations run on the keep-alive connection handed back by freshDb,
  // so tests never manage connections of their own or depend on DB internals.

  def exec(conn: java.sql.Connection, sql: String): Unit =
    conn.createStatement().execute(sql)

  def tableExists(conn: java.sql.Connection, table: String): Boolean =
    query(conn, s"SELECT name FROM sqlite_master WHERE type = 'table' AND name = '$table'")
      .nonEmpty

  def countRows(conn: java.sql.Connection, table: String): Int =
    query(conn, s"SELECT COUNT(*) FROM $table").head.toInt

  def metaRows(conn: java.sql.Connection): Vector[(String, String)] =
    val rs = conn.createStatement().executeQuery(
      "SELECT key, value FROM schema_meta ORDER BY key")
    val builder = Vector.newBuilder[(String, String)]
    while rs.next() do builder += ((rs.getString(1), rs.getString(2)))
    builder.result()

  def metaValue(conn: java.sql.Connection, key: String): Option[String] =
    query(conn, s"SELECT value FROM schema_meta WHERE key = '$key'").headOption

  def query(conn: java.sql.Connection, sql: String): Vector[String] =
    val rs = conn.createStatement().executeQuery(sql)
    val builder = Vector.newBuilder[String]
    while rs.next() do builder += rs.getString(1)
    builder.result()

  val tests = Tests:

    // --- usingConnection contract ---

    test("usingConnection returns the function's result"):
      val (keeper, db) = freshDb()
      try
        assert(await(db.usingConnection(conn => 1 + 1)) == 2)
      finally
        keeper.close()
        db.close()

    test("usingConnection returns a Future and runs operations asynchronously"):
      val (keeper, db) = freshDb()
      try
        val f = db.usingConnection(conn => 42)
        assert(f.isInstanceOf[Future[?]])
        assert(await(f) == 42)
      finally
        keeper.close()
        db.close()

    test("connections commit on success"):
      val (keeper, db) = freshDb()
      try
        await(db.usingConnection: conn =>
          given java.sql.Connection = conn
          anorm.SQL("CREATE TABLE t (x INTEGER)").execute()
        )
        // The keeper connection must observe the committed table.
        assert(tableExists(keeper, "t"))
      finally
        keeper.close()
        db.close()

    test("a thrown exception triggers a rollback and fails the Future"):
      val (keeper, db) = freshDb()
      try
        // Create and commit a table, then throw inside a failing transaction.
        await(db.usingConnection: conn =>
          given java.sql.Connection = conn
          anorm.SQL("CREATE TABLE t (x INTEGER)").execute()
        )
        val failed = db.usingConnection: conn =>
          given java.sql.Connection = conn
          anorm.SQL("INSERT INTO t VALUES (1)").execute()
          throw RuntimeException("boom")
        val ex = intercept[RuntimeException](await(failed))
        assert(ex.getMessage == "boom")
        // The rolled-back insert must not be visible afterwards.
        assert(countRows(keeper, "t") == 0)
      finally
        db.close()
        keeper.close()

    // --- init() contract ---

    test("init() creates the schema when the database is empty"):
      val (keeper, db) = freshDb()
      try
        await(db.init())
        assert(tableExists(keeper, "schema_meta"))
        assert(metaValue(keeper, "schema_version") == Some(DB.currentSchemaVersion))
      finally
        db.close()
        keeper.close()

    test("init() on an up-to-date database does nothing"):
      val (keeper, db) = freshDb()
      try
        await(db.init())
        val metaBefore = metaRows(keeper)
        // Second init must leave the schema untouched.
        await(db.init())
        assert(metaRows(keeper) == metaBefore)
      finally
        db.close()
        keeper.close()

    test("init() fails with MismatchingSchemaVersion on a foreign version"):
      // Build a Jobseeker-shaped database, then rewrite the version row to
      // simulate a database at a different schema_version.
      val foreignVersion = if DB.currentSchemaVersion == "9" then "8" else "9"
      val (keeper, db) = freshDb()
      try
        await(db.init())
        exec(keeper, s"UPDATE schema_meta SET value = '$foreignVersion' WHERE key = 'schema_version'")
        val ex = intercept[DB.MismatchingSchemaVersion]:
          await(db.init())
        assert(ex.foundVersion == foreignVersion)
      finally
        db.close()
        keeper.close()

    test("init() fails with NotOurDatabase on a foreign database"):
      // A non-empty database with no schema_meta at all.
      val (keeper, db) = freshDb()
      try
        exec(keeper, "CREATE TABLE someone_else (x INTEGER)")
        keeper.commit()
        val ex = intercept[DB.NotOurDatabase](await(db.init()))
        assert(ex.databaseFile.nonEmpty)
        // The foreign table must be untouched.
        assert(tableExists(keeper, "someone_else"))
      finally
        db.close()
        keeper.close()

    test("exception classes carry reportable messages and pattern-match"):
      val mismatch = DB.MismatchingSchemaVersion("7")
      assert(mismatch.getMessage.contains("7"))
      val notOurs = DB.NotOurDatabase("/tmp/other.db")
      assert(notOurs.getMessage.contains("/tmp/other.db"))
      // Both must be matchable as Exceptions and extractable by case class.
      val thrown: Throwable = mismatch
      thrown match
        case DB.MismatchingSchemaVersion(v) => assert(v == "7")
        case _ => assert(false)

    // --- close() contract ---

    test("close() shuts the manager down cleanly"):
      val (keeper, db) = freshDb()
      try
        db.close() // documented as Unit; must not throw
      finally keeper.close()

    test("DB composes with util.Using as AutoCloseable"):
      val (keeper, db) = freshDb()
      try
        val usingResult = scala.util.Using.apply(db)(_ => ()) // must complete without throwing
        assert(usingResult.isSuccess)
      finally keeper.close()
