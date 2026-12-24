package jobseeker.persistence

import anorm.*
import java.sql

import scala.util.{Try, Success, Failure}
import scala.collection.mutable

import jobseeker.core.*
import scala.util.Using
import org.sqlite.SQLiteConfig
import org.sqlite.SQLiteConfig.JournalMode
import theater.*
import scala.concurrent.{Future, ExecutionContext}

/** Some static utilities for the DB connection manager.
  */
object DB:
  /** The database holds a schema, but it is not the one we declare.
    *
    * @param foundVersion
    *  The `schema_version` value found in `schema_meta`
    */
  case class MismatchingSchemaVersion(foundVersion: String) extends Exception:
    override def getMessage: String =
      s"Database schema version mismatch: found '$foundVersion'."

  /** The database is not empty, but carries no `schema_version`. It belongs
    * to another application, and we refuse to overwrite or alter it.
    *
    * @param databaseFile
    *  Path to the database file that is not ours
    */
  case class NotOurDatabase(databaseFile: String) extends Exception:
    override def getMessage: String =
      s"Database '$databaseFile' is not a Jobseeker database; refusing to alter it."

  /** The schema version this manager declares, compared against the
    * `schema_version` row of `schema_meta` by `init()`.
    *
    * Bumped by hand on every DDL edit, per docs/CACHE_SCHEMA.md section 4.5.
    * The bump is procedural rather than mechanical, so it can drift from the
    * DDL if an edit forgets it.
    */
  val currentSchemaVersion: String = "2"

  /** The resource holding the DDL for [[currentSchemaVersion]]. Renamed with
    * every version bump, so the two never disagree.
    */
  val schemaScript: String = "schema_2.sql"


  private enum Proto:
    case Run[A](reply: Actor[Try[A]], fn: sql.Connection => A)
    case Stop

/** The database connection manager. Use this to acquire connections with
  * `usingConnection`, or to shut down the manager with `close`. It also
  * implements AutoCloseable, so it can be used with `util.Using`.
  *
  * @param config
  *  Database contiguration
  */
class DB(config: CacheConfig)(using ExecutionContext) extends AutoCloseable:
  private val connectionLock = new java.lang.Object
  private val sqliteConfig = new SQLiteConfig
  sqliteConfig.setJournalMode(JournalMode.DELETE)
  sqliteConfig.setPageSize(8192)
  sqliteConfig.enforceForeignKeys(true)

  // Important to understand: SQLite doesn't deal with concurrency well.
  // So we wrap operations on a SQLite connection with an actor to force
  // there to only be a single process interacting with the database at
  // any time while still being able to provide database access to the
  // rest of the application.
  private val connectionManager: Actor[DB.Proto] =
    import DB.Proto.*
    val conn = sqliteConfig.createConnection(config.jdbcUrl)
    // Commit and rollback only apply inside an explicit transaction; the
    // manager opens one per operation so its documented commit/rollback
    // behavior holds regardless of what the operation ran.
    conn.setAutoCommit(false)

    Actor.start[DB.Proto]:
      case Run(ret, fn) =>
        val result = Try(fn(conn))
        if result.isSuccess then conn.commit() else conn.rollback()
        ret ! result
        State.Same

      case Stop =>
        conn.close()
        State.Stop

  /** Check if the database needs to be initialized. Initialize it if necessary.
    *
    * The schema version this manager expects is [[DB.currentSchemaVersion]],
    * and the DDL that declares it is `schema_2.sql` in our resources. Both
    * move together: a DDL edit bumps the constant and renames the script.
    *
    * Verification proceeds in two parts:
    *
    * Part 1 — check the schema and version:
    *   - `schema_meta` exists with columns `key TEXT PRIMARY KEY` and
    *     `value TEXT NOT NULL`, and its `schema_version` row reads
    *     [[DB.currentSchemaVersion]]: do nothing, the schema is known and
    *     up-to-date.
    *   - `schema_meta` does not exist: continue to part 2.
    *   - The `schema_version` value is anything other than
    *     [[DB.currentSchemaVersion]]: fail with
    *     `MismatchingSchemaVersion(<found version number>)`.
    *
    * Part 2 — check the database contents:
    *   - The database is new, or contains no schema: apply the
    *     [[DB.schemaScript]] resource to build up our schema.
    *   - The database contains a schema without `schema_version`: fail with
    *     `NotOurDatabase(<database file path>)`, because we refuse to
    *     overwrite or alter an existing database belonging to another
    *     application.
    *
    * @return
    *   Future[Unit] as synchronization event that completes when we're done
    *   initializing the database.
    */
  def init(): Future[Unit] = usingConnection: conn =>
    given sql.Connection = conn

    // Reusable parser collecting the first column of every row as a string.
    val firstString: ResultSetParser[List[String]] = SqlParser.str(1).*

    // Part 1 — check the schema and version.
    val schemaMetaExists =
      SQL("SELECT name FROM sqlite_master WHERE type = 'table' AND name = 'schema_meta'")
        .as[List[String]](firstString)
        .nonEmpty

    if schemaMetaExists then
      val foundVersions =
        SQL"SELECT value FROM schema_meta WHERE key = 'schema_version'"
          .as[List[String]](firstString)
      val foundVersionOpt = foundVersions.headOption
      foundVersionOpt match
        // schema is known and up-to-date
        case Some(found) if found == DB.currentSchemaVersion => ()
        case Some(found) => throw DB.MismatchingSchemaVersion(found)
        // schema_meta exists but carries no schema_version row: treat the
        // database as foreign and refuse to alter it.
        case None => throw DB.NotOurDatabase(config.databaseFile.getOrElse("<unknown>"))
    else
      // Part 2 — check the database contents.
      // page_count is 0 for a brand-new database and at least 1 for any
      // database with committed content, so it distinguishes "new" from
      // "someone else's" even when their tables are invisible to us
      // (SQLite's internal indexes live in negative-type rows).
      val pageCount =
        SQL("PRAGMA page_count")
          .as[List[Long]](SqlParser.long(1).*).headOption
          .getOrElse(0L)

      if pageCount > 0 then
        // The database carries a schema without schema_version: it belongs
        // to another application.
        throw DB.NotOurDatabase(config.databaseFile.getOrElse("<unknown>"))

      // The database is new, or contains no schema: apply our schema script.
      // The script carries multiple statements (PRAGMAs, DDL, seed rows),
      // so strip comments, split on semicolons, and run each statement.
      val script = Using(scala.io.Source.fromResource(DB.schemaScript))(
        _.getLines().map(_.replaceAll("--.*$", "")).mkString("\n")
      ).get
      val statements = script.split(";").map(_.trim).filter(_.nonEmpty)
      Using(conn.createStatement()): stmt =>
        statements.foreach(stmt.execute)

  /** Run an operation with a connection. Operations run asynchronously, so
    * a Future is returned. Accepts the calling context's ExecutionContext, since
    * this is an async action that should run in the caller's environment.
    *
    * Use it like this since this is Scala 3, and ANORM's docs are in desparate
    * need of updating:
    *
    * ```scala
    * db.usingConnection: conn =>
    *   given sql.Connection = conn
    *   // ... your ANORM operations here ...
    * ```
    *
    * Connections commit on success. All exceptions thrown trigger a rollback, and
    * will be pushed up into the returned Future.
    *
    * @param fn
    *   The function to use
    * @return
    *   A Future result
    */
  def usingConnection[A](fn: sql.Connection => A)(using ExecutionContext): Future[A] =
    connectionManager
      .ask[Try[A]](reply => DB.Proto.Run(reply, fn))
      .map(_.get)

  def close(): Unit =
    connectionManager ! DB.Proto.Stop
