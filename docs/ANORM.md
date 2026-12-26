# Anorm Guide — scala-jobseeker

Status: **Reference — written from the Anorm 3.1.0 sources and from working code in `DB.init()`**
Last updated: **2026-12-23**
Owner: wesle

A cheat sheet for using `org.playframework.anorm::anorm:3.1.0` (Scala 3) in
this project. Written so we never have to crack open the sources jar again.
Every pattern here is one that compiles and passes tests in this repo; the
traps section records what *doesn't* compile and why.

Contents:

1. Where things live
2. Running queries and parsing results
3. The `SQL"..."` interpolator
4. Binding parameters: `.on`, `.onParams`, `.bind`
5. Executing statements
6. The multi-statement script escape hatch
7. Traps and near-misses
8. How this pairs with `DB`

---

## 1. Where things live

`import anorm.*` brings in everything we use. The key types:

| Type | What it is |
|---|---|
| `anorm.SQL(stmt: String): SqlQuery` | Entry point. Parses a SQL string into a prepared query. |
| `anorm.SQL(args: ParameterValue*)` | The interpolator form; produces a `SimpleSql[Row]` directly (see section 3). |
| `SqlQuery` | A query without parameter values. Has `as`, `asSimple`, `execute`, `on`, `bind`, `withResult`. |
| `SimpleSql[T]` | A query bound to parameter values and a row parser. |
| `BatchSql` | A query with many parameter sets, executed as one JDBC batch (section 4). |
| `RowParser[+A]` | Parses one row into an `A`. Extends `Row => SqlResult[A]`. |
| `ResultSetParser[+A]` | Parses the whole result set into an `A`. |
| `SqlResult[+A]` | Anorm's own result type: `Success(a)` or `Error(msg)`. **Not** `scala.util.Try`. |
| `SqlParser` | Combinator factory: `str`, `int`, `long`, `bool`, `scalar[T]`, `get[T]`, etc. |
| `Column[A]` | Typeclass for reading a column value as `A`. Supplies the implicit conversions `SqlParser.str` and friends need. |

---

## 2. Running queries and parsing results

The shape is always:

```scala
SQL("SELECT ...").as[T](resultSetParser)   // returns T, throws on error
```

**Only the `Connection` needs to be implicit.** `.as` takes the parser as an
*explicit* parameter; the implicit it requires is `java.sql.Connection`. So
inside a `DB` operation, the `given` is for the connection, and the parser is
an ordinary value:

```scala
db.usingConnection: conn =>
  given sql.Connection = conn                    // this is the implicit
  val parser: ResultSetParser[List[String]] = SqlParser.str(1).*
  SQL("SELECT name FROM ...").as[List[String]](parser)  // parser passed explicitly
```

Do **not** declare parsers as `given`s — nothing resolves them implicitly.

### 2a. Reusable parsers

Define once, reuse everywhere. A `RowParser` becomes a `ResultSetParser`
with `.*` (list), `.+` (non-empty list), `.single` (exactly one row), or
`.singleOpt` (zero or one row).

```scala
// All first-column values, as a list:
val firstString: ResultSetParser[List[String]] = SqlParser.str(1).*

// Then:
SQL("SELECT name FROM sqlite_master WHERE type = 'table'")
  .as[List[String]](firstString)
```

Column access by name or position:

```scala
SqlParser.str("column_name")   // by name
SqlParser.str(1)               // by position, 1-based
SqlParser.int("n")
SqlParser.long(1)
```

Note the type argument on `.as` must match the parser's output: a `.*`
parser yields `List[String]`, so write `.as[List[String]](...)`, not
`.as[String](...)`.

### 2b. Optionality

- `rowParser.?` → `RowParser[Option[A]]` (missing/null column → `None`).
- `.singleOpt` → `ResultSetParser[Option[A]]` (no rows → `None`).

Example — read a single value that may not exist:

```scala
SQL"SELECT value FROM schema_meta WHERE key = 'schema_version'"
  .as[Option[String]](SqlParser.str("value").singleOpt)
```

### 2c. Safe variants

- `.asTry[T](parser)` → `Try[T]` instead of throwing.
- `.asTry[T](parser, aliaser)` with a `ColumnAliaser` for column aliasing.

We don't currently use these; `DB.usingConnection` already converts thrown
exceptions into failed `Future`s, so throwing inside an operation is fine.

---

## 3. The `SQL"..."` interpolator

`anorm` defines an implicit class on `StringContext`:

```scala
implicit class SqlStringInterpolation(val sc: StringContext) extends AnyVal:
  def SQL(args: ParameterValue*) = ...
```

So `SQL"...$value..."` (or `${...}`) embeds values **as bound parameters**,
not as string concatenation. It returns a `SimpleSql[Row]` with the values
already bound — there is no separate parsing step, and no `.on`/`.bind`
chaining needed afterward:

```scala
given sql.Connection = conn
SQL"SELECT value FROM schema_meta WHERE key = 'schema_version'".as[...](...)
SQL"INSERT INTO t (x) VALUES ($x)".execute()
```

This is what `DB.init()` uses for the `schema_version` lookup. Use it
wherever values are interpolated; it's the safe default and prevents SQL
injection by construction.

Notes:

- The interpolated form produces `SimpleSql[Row]`; the plain `SQL("...")`
  form produces `SqlQuery`. Both support `.as`, `.execute`, `.executeUpdate`.
- Values must have a `ToStatement`/`ParameterValue` conversion; primitives
  and common types work out of the box.
- For literal SQL text with no values, plain `SQL("...")` reads better.

---

## 4. Binding parameters: `.on`, `.onParams`, `.bind`

Three ways to feed parameters into a `SqlQuery` (the plain-string form).
All return a `SimpleSql[Row]` ready to `.as`/`.execute`.

### 4a. `.on(name -> value)` — named parameters

Placeholders in the SQL text are written `{name}`:

```scala
SQL("SELECT * FROM table WHERE id = {id}").on("id" -> 1)
SQL("INSERT INTO t (x, y) VALUES ({x}, {y})").on("x" -> "a", "y" -> 2)
```

Names must match the placeholders exactly; mismatches throw at preparation.

### 4b. `.onParams(v1, v2, ...)` — positional parameters

Values zip onto placeholders in their initial (left-to-right) order:

```scala
SQL("SELECT * FROM table WHERE name = {name} AND lang = {lang}")
  .onParams("alice", "en")
```

Fragile if the SQL changes — prefer `.on` or the interpolator.

### 4c. `.bind(value)` — bind a whole case class

`.bind[U](value)` needs an implicit `ToParameterList[U]` and expands the
value into named parameters. For case classes, generate the conversion with
the macro:

```scala
import anorm.Macro

case class Posting(title: String, company: String)

given toParams: ToParameterList[Posting] = Macro.toParameters[Posting]

SQL("INSERT INTO t (title, company) VALUES ({title}, {company})")
  .bind(Posting("Engineer", "Acme"))
```

`Macro.toParameters` also accepts a separator (`Macro.toParameters[T]("_")`)
and projections to remap field names to placeholder names. Sealed traits
are supported too.

**Batch execution** pairs naturally with `.bind`: `BatchSql` runs the same
statement against many parameter sets in one JDBC batch — the shape the
cache's batch protocol (`docs/DEDUPLICATION.md` section 7; details in
`docs/CACHE_SCHEMA.md` sections 4–5) will want:

```scala
val batch = BatchSql(
  "INSERT INTO t (title, company) VALUES ({title}, {company})",
  Seq(NamedParameter("title" -> "a", "company" -> "Acme")),
  Seq(NamedParameter("title" -> "b", "company" -> "Beta"))
)
batch.execute()   // Array[Int], one count per execution
```

or bind a sequence of case classes:

```scala
batch.bind(Seq(postingA, postingB))
```

We haven't written batch code yet; record the shape now so the batch
protocol work has a reference.

---

## 5. Executing statements

For anything that isn't a query — DDL, INSERTs, UPDATEs:

```scala
SQL("CREATE TABLE t (x INTEGER)").execute()       // Boolean: true if a ResultSet came back
SQL("INSERT INTO t VALUES ($x)").execute()        // via interpolator, section 3
SQL("INSERT INTO t VALUES ({x})").on("x" -> 1).execute()
SQL("UPDATE t SET x = $x WHERE id = $id").execute()
```

- `.execute()` returns `true` if the statement produced a result set,
  `false` for plain updates. We ignore the return value for DDL.
- `.executeUpdate()` throws if the statement is a query rather than an update.
- `.executeInsert[A](parser)` runs an INSERT and parses generated keys
  (default: `Option[Long]`). Useful when we need `posting_id` back.

**`execute()` runs exactly one statement.** See section 6 for scripts.

---

## 6. The multi-statement script escape hatch

Anorm cannot run a multi-statement SQL string — `SQL(script).execute()`
reports success but silently applies nothing (see traps, item 3). For a
script like `jobseeker/resources/schema_2.sql`, split it yourself and run
each statement through a raw JDBC `Statement`:

```scala
val script = Using(scala.io.Source.fromResource(DB.schemaScript))(
  _.getLines().map(_.replaceAll("--.*$", "")).mkString("\n")
).get
val statements = script.split(";").map(_.trim).filter(_.nonEmpty)
Using(conn.createStatement()): stmt =>
  statements.foreach(stmt.execute)
```

Notes:

- `scala.io.Source.fromResource` reads from the classpath; mill puts
  `jobseeker/resources` there automatically.
- Strip `--` comments before splitting; a comment containing a semicolon
  would otherwise break the split.
- `PRAGMA` statements work fine through `Statement.execute`.
- This lives in `DB.init()` only. Per the design (CACHE_SCHEMA.md section
  1), statements are written where they are used; this is the one place a
  raw JDBC `Statement` is justified.

---

## 7. Traps and near-misses

Everything below cost us a compile cycle or a debugging session. Don't
re-learn these.

1. **There is no `anorm.parser` combinator in 3.1.0.** The classic
   `parser(t => ...)` / `SqlParser.str.map(...)` style from older Anorm
   docs does not exist here. Use `SqlParser.str/int/long/...` or
   `RowParser(f)` directly.

2. **`SqlQuery` has no `query`, `update`, or `parser` member.** The old
   `SQL("...").query(...)` and `.update()` idioms are gone. Reads go
   through `.as[T](parser)`; writes through `.execute()` /
   `.executeUpdate()`.

3. **`SQL(multiStatementScript).execute()` lies.** It returns `Success`
   but applies nothing — no tables, no error. Verified empirically while
   writing `init()`: the table list was empty afterward. Always split
   scripts (section 6).

4. **`SqlResult` is Anorm's own type, not `scala.util.Try`.** If you hand
   a `RowParser` to `RowParser(f: Row => SqlResult[A])`, the function must
   return `anorm.Success(...)` or `anorm.Error(...)`. Wrapping in
   `scala.util.Success` does not typecheck. In practice you rarely hand-roll
   a parser — `SqlParser.str(1).*` covers our needs.

5. **`.as[T]` type argument must match the parser's output.**
   `SqlParser.str(1).*` is a `ResultSetParser[List[String]]`, so use
   `.as[List[String]](...)`. Mismatches give confusing "Found:
   ResultSetParser[List[String]], Required: ResultSetParser[String]" errors.

6. **Parsers are explicit parameters, not `given`s.** Only the
   `java.sql.Connection` is resolved implicitly (by `.as`/`.execute`).
   Declaring a parser `given` works but is misleading — nothing summons it.

7. **Pattern-matching needs a `val` binding.** This one isn't Anorm, but
   bit us in `init()`: chaining `.headOption` inline into a `match` broke
   extraction of the bound variable in Scala 3 whitespace syntax. Bind
   first, then match:

   ```scala
   val foundVersionOpt = foundVersions.headOption
   foundVersionOpt match
     case Some("1") => ...
   ```

8. **`Row.get` is package-private to anorm.** `row.get[T](name)` and
   `row.getIndexed(i)` cannot be called from outside the `anorm` package.
   The public surface is `row.asList` (a `List[Any]` where NULL columns are
   `None` per the column metadata) and `Row.unapplySeq`. `PostingCodec`'s
   row parsers read positionally through `asList`, which means a query must
   select the columns in the order the parser expects — `rowColumns` on the
   codec is the contract.

9. **SQLite boxes every INTEGER as `java.lang.Integer`.** A column declared
   `INTEGER` holding a value that fits in 32 bits arrives boxed as
   `Integer`, not `Long`, so casting `asList` values to `Long` throws
   `ClassCastException`. Widen through `Number.longValue()` instead of
   casting — `PostingCodec.optLong` is the pattern.

10. **`.as[T]` with a `.*` parser needs `List[T]`.** `parser.*` is a
    `ResultSetParser[List[A]]`, so `.as(List[A](parser.*))` does not compile;
    write `.as[List[A]](parser.*)`.

---

## 8. How this pairs with `DB`

`jobseeker.persistence.DB` owns the connection lifecycle; Anorm operations
run inside `usingConnection`:

```scala
def someOp(): Future[Unit] = db.usingConnection: conn =>
  given sql.Connection = conn
  // Anorm operations here; thrown exceptions roll back and fail the Future.
```

- The connection is managed by a single actor (`DB`); all work is
  serialized. Don't open connections of your own.
- `autoCommit` is off; the manager commits on success and rolls back on
  any thrown exception. That means **writes made through a raw connection
  outside `usingConnection` are uncommitted** — they're invisible to the
  manager until committed. This mattered in `DBSuite`: a foreign table
  created via `keeper` needed `keeper.commit()` before `init()` could see
  it. If a test writes through a raw connection, commit it.
- `init()` is the only place that touches the database outside Anorm
  queries (the script execution, section 6).