/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.rust.codegen.sql

import java.nio.file.Files
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import software.amazon.smithy.codegen.core.CodegenException
import software.amazon.smithy.model.node.Node
import software.amazon.smithy.model.node.ObjectNode
import software.amazon.smithy.model.validation.ValidatedResultException
import software.amazon.smithy.rust.codegen.core.testutil.IntegrationTestParams
import software.amazon.smithy.rust.codegen.core.testutil.asSmithyModel
import software.amazon.smithy.rust.codegen.server.smithy.testutil.HttpTestType
import software.amazon.smithy.rust.codegen.server.smithy.testutil.HttpTestVersion
import software.amazon.smithy.rust.codegen.server.smithy.testutil.MultiVersionTestFailure
import software.amazon.smithy.rust.codegen.server.smithy.testutil.serverIntegrationTest

/**
 * Snapshot tests for the SQL codegen decorator: generate a crate from a small tabled model and
 * assert the emitted `sql` module, committed DDL, and Cargo feature wiring contain the expected
 * generated shapes.
 *
 * These tests never run cargo and never touch a database — they assert on the generated source text
 * only. The end-to-end Postgres round-trip lives in the `codegen-sql-test` projection.
 */
class SqlCodegenSnapshotTest {
    private val model =
        """
        ${'$'}version: "2.0"

        namespace com.example.sqltest

        use aws.protocols#restJson1
        use smithy.api#http
        use smithy.api#httpLabel
        use smithy.sql#crud
        use smithy.sql#references
        use smithy.sql#serverDefault
        use smithy.sql#table

        @pattern("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
        string Id

        enum Tier {
            LOW = "low"
            HIGH = "high"
        }

        @table(name: "widgets")
        structure Widget {
            @required
            @serverDefault({ value: "uuid4" })
            id: Id

            @required
            @length(min: 1, max: 64)
            name: String

            tier: Tier

            data: Document

            @serverDefault({ value: "now" })
            createdAt: Timestamp
        }

        @table(name: "gadgets")
        structure Gadget {
            @required
            @serverDefault({ value: "uuid4" })
            id: Id

            @required
            @references(table: "widgets")
            widget: Id
        }

        structure CreateWidgetInput {
            @required
            name: String

            tier: Tier

            data: Document
        }

        structure GetWidgetInput {
            @required
            id: Id
        }

        structure UpsertWidgetInput {
            id: Id

            @required
            name: String

            tier: Tier
        }

        structure UpdateWidgetInput {
            @required
            id: Id

            name: String

            tier: Tier
        }

        @crud(name: "widgets", mode: "create")
        operation CreateWidget {
            input: CreateWidgetInput
            output: Widget
        }

        @crud(name: "widgets", mode: "get")
        operation GetWidget {
            input: GetWidgetInput
            output: Widget
        }

        @crud(name: "widgets", mode: "upsert")
        operation UpsertWidget {
            input: UpsertWidgetInput
            output: Widget
        }

        @crud(name: "widgets", mode: "update")
        operation UpdateWidget {
            input: UpdateWidgetInput
            output: Widget
        }

        @restJson1
        service WidgetService {
            version: "2023-01-01",
            operations: [CreateWidget, GetWidget, UpsertWidget, UpdateWidget]
        }

        apply CreateWidget @http(method: "POST", uri: "/widgets")
        apply GetWidget @http(method: "GET", uri: "/widgets/{id}")
        apply GetWidgetInput${'$'}id @httpLabel
        apply UpsertWidget @http(method: "PUT", uri: "/widgets")
        apply UpdateWidget @http(method: "PATCH", uri: "/widgets")
        """
            .asSmithyModel()

    /** The `customizationConfig.sql.dialect` plugin setting, as merged into the test plugin config. */
    private fun dialectSettings(dialect: String): ObjectNode =
        Node.objectNodeBuilder()
            .withMember(
                "customizationConfig",
                Node.objectNodeBuilder()
                    .withMember(
                        "sql",
                        Node.objectNodeBuilder()
                            .withMember("dialect", Node.from(dialect))
                            .build(),
                    )
                    .build(),
            )
            .build()

    @Test
    fun `generates row structs, CRUD functions, conversions, handlers, and the registration macro`() {
        serverIntegrationTest(
            model,
            IntegrationTestParams(
                service = "com.example.sqltest#WidgetService",
                command = { path ->
                    val sql = Files.readString(path.resolve("src/sql.rs"))

                    // Row structs derive sqlx::FromRow.
                    check(sql.contains("pub struct WidgetRow")) { "missing WidgetRow struct" }
                    check(sql.contains("sqlx::FromRow")) { "row struct does not derive sqlx::FromRow" }
                    check(sql.contains("pub struct GadgetRow")) { "missing GadgetRow struct" }

                    // Per-table get/delete (generated even though `gadgets` has no CRUD operation).
                    check(sql.contains("pub async fn get_widgets")) { "missing get_widgets" }
                    check(sql.contains("pub async fn delete_widgets")) { "missing delete_widgets" }
                    check(sql.contains("pub async fn get_gadgets")) { "missing get_gadgets" }
                    check(sql.contains("pub async fn delete_gadgets")) { "missing delete_gadgets" }

                    // FK list function for the gadgets.widget foreign key.
                    check(sql.contains("pub async fn list_by_widget")) { "missing list_by_widget" }

                    // Operation-specific insert (create mode).
                    check(sql.contains("pub async fn insert_widgets")) { "missing insert_widgets" }
                    check(sql.contains("INSERT INTO widgets")) { "insert statement missing" }

                    // Computed server defaults are delegated to the database: the committed DDL
                    // carries the dialect-specific DEFAULT expression, and the generated code
                    // never fills uuid4/now itself.
                    check(!sql.contains("::uuid::Uuid::new_v4()")) { "generated code still fills uuid4 in Rust" }
                    check(!sql.contains("::chrono::Utc::now()")) { "generated code still fills now in Rust" }

                    // The upsert's conflict key is optional in the input, so the function branches
                    // at runtime: the key-less INSERT leaves the column out and lets the database
                    // DEFAULT generate it.
                    check(sql.contains("if let ::std::option::Option::Some(value) = &input.id")) {
                        "upsert does not branch on the optional conflict key"
                    }

                    // Row -> output conversion validates at the model boundary.
                    check(sql.contains("pub fn create_widget_output_from_row")) { "missing create conversion" }
                    check(sql.contains("pub fn get_widget_output_from_row")) { "missing get conversion" }

                    // Handler factories for both CRUD operations.
                    check(sql.contains("pub fn create_widget_handler")) { "missing create_widget_handler" }
                    check(sql.contains("pub fn get_widget_handler")) { "missing get_widget_handler" }

                    // Handlers are named Clone structs whose Future is a concrete boxed Send
                    // future: the service builder's tower plugin chain requires Clone handlers
                    // with Send futures, which an opaque `impl Handler` return type hides.
                    check(sql.contains("pub struct CreateWidgetHandler")) { "missing CreateWidgetHandler struct" }
                    check(sql.contains("pub struct GetWidgetHandler")) { "missing GetWidgetHandler struct" }
                    check(sql.contains("#[derive(::std::clone::Clone)]")) { "handler struct does not derive Clone" }
                    check(
                        sql.contains("operation::Handler<crate::operation_shape::CreateWidget, ()>"),
                    ) { "missing Handler impl for CreateWidget" }
                    check(sql.contains("crate::output::CreateWidgetOutput")) { "handler future does not name the output type" }
                    check(sql.contains("crate::error::CreateWidgetError")) { "handler future does not name the error type" }
                    check(sql.contains("+ Send")) { "handler future is not a Send future" }
                    check(sql.contains("Box::pin(async move")) { "handler body does not box an async block" }

                    // The registration macro chains every CRUD service setter.
                    check(sql.contains("macro_rules! register_crud_handlers")) { "missing register_crud_handlers" }
                    check(sql.contains(".create_widget(")) { "macro does not chain create_widget" }
                    check(sql.contains(".get_widget(")) { "macro does not chain get_widget" }

                    // The CRUD error enum.
                    check(sql.contains("pub enum CrudError")) { "missing CrudError" }

                    // The default dialect is Postgres: PgPool, numbered placeholders, RETURNING,
                    // and the ON CONFLICT / EXCLUDED upsert spelling.
                    check(sql.contains("::sqlx::PgPool")) { "default dialect is not Postgres" }
                    check(sql.contains("WHERE id = ${'$'}1")) { "Postgres get does not use a numbered placeholder" }
                    check(sql.contains("RETURNING *")) { "Postgres write does not use RETURNING" }
                    check(sql.contains("ON CONFLICT (id) DO UPDATE SET")) { "Postgres upsert clause missing" }
                    check(sql.contains("EXCLUDED.name")) { "Postgres upsert does not reference EXCLUDED" }
                    check(sql.contains("COALESCE(EXCLUDED.tier, widgets.tier)")) {
                        "Postgres upsert does not COALESCE optional columns onto the existing row"
                    }
                    check(!sql.contains("ON DUPLICATE KEY UPDATE")) { "Postgres upsert uses MySQL syntax" }

                    // Cargo feature wiring: the sql feature activates the optional runtime deps.
                    val manifest = Files.readString(path.resolve("Cargo.toml"))
                    check(manifest.contains("sql = [")) { "Cargo.toml missing the sql feature" }
                    check(manifest.contains("dep:sqlx")) { "sql feature does not activate sqlx" }
                    check(manifest.contains("[dependencies.sqlx]")) { "Cargo.toml missing sqlx dependency" }
                    check(manifest.contains("optional = true")) { "sqlx dependency is not optional" }

                    // The committed DDL is emitted next to the crate and is never applied.
                    val ddl = Files.readString(path.resolve("schema.sql"))
                    check(ddl.contains("CREATE TABLE widgets")) { "DDL missing widgets table" }
                    check(ddl.contains("id uuid NOT NULL")) { "DDL missing uuid primary key" }
                    check(ddl.contains("CHECK (tier IN ('low', 'high'))")) { "DDL missing enum CHECK constraint" }
                    check(ddl.contains("data jsonb")) { "DDL missing Document jsonb column" }
                    check(ddl.contains("created_at timestamptz")) { "DDL missing timestamptz column" }
                    check(ddl.contains("CREATE TABLE gadgets")) { "DDL missing gadgets table" }
                    check(ddl.contains("FOREIGN KEY")) { "DDL missing foreign key constraint" }

                    // Computed defaults live in the DDL as dialect-specific DEFAULT expressions.
                    check(ddl.contains("DEFAULT gen_random_uuid()")) { "DDL missing computed uuid4 default" }
                    check(ddl.contains("DEFAULT now()")) { "DDL missing computed now default" }
                },
            ),
            testCoverage = HttpTestType.Only(HttpTestVersion.HTTP_0_X),
        )
    }

    @Test
    fun `sqlite dialect selects the SQLite pool, numbered placeholders, and ON CONFLICT upserts`() {
        serverIntegrationTest(
            model,
            IntegrationTestParams(
                service = "com.example.sqltest#WidgetService",
                additionalSettings = dialectSettings("sqlite"),
                command = { path ->
                    val sql = Files.readString(path.resolve("src/sql.rs"))

                    // Every CRUD function takes a `SqlitePool` and every handler holds one.
                    check(sql.contains("pool: &::sqlx::SqlitePool")) { "CRUD functions do not take a SqlitePool" }
                    check(sql.contains("pool: ::sqlx::SqlitePool")) { "handlers do not hold a SqlitePool" }
                    check(!sql.contains("::sqlx::PgPool")) { "SQLite crate still references PgPool" }
                    check(!sql.contains("::sqlx::MySqlPool")) { "SQLite crate still references MySqlPool" }

                    // SQLite uses numbered placeholders ($1, $2, ...), like Postgres.
                    check(sql.contains("WHERE id = ${'$'}1")) { "SQLite get does not use a numbered placeholder" }
                    check(sql.contains("${'$'}1, ${'$'}2")) { "SQLite write does not use numbered placeholders" }

                    // SQLite supports RETURNING (3.35+), so writes still hand the row back directly
                    // and there is no SELECT-back.
                    check(sql.contains("RETURNING *")) { "SQLite write does not use RETURNING" }
                    check(!sql.contains("ON DUPLICATE KEY UPDATE")) { "SQLite upsert uses MySQL syntax" }
                    check(sql.contains("ON CONFLICT (id) DO UPDATE SET")) { "SQLite upsert clause missing" }
                    check(sql.contains("EXCLUDED.name")) { "SQLite upsert does not reference EXCLUDED" }
                    check(sql.contains("COALESCE(EXCLUDED.tier, widgets.tier)")) {
                        "SQLite upsert does not COALESCE optional columns onto the existing row"
                    }

                    // The sqlx dependency activates the SQLite driver feature only.
                    val manifest = Files.readString(path.resolve("Cargo.toml"))
                    check(manifest.contains("\"sqlite\"")) { "Cargo.toml does not activate the sqlite driver feature" }
                    check(!manifest.contains("\"mysql\"")) { "Cargo.toml activates the wrong driver feature" }
                    check(!manifest.contains("\"postgres\"")) { "Cargo.toml activates the wrong driver feature" }

                    // The committed DDL is SQLite-flavored: UUIDs, timestamps, and JSON are TEXT.
                    val ddl = Files.readString(path.resolve("schema.sql"))
                    check(ddl.contains("CREATE TABLE widgets")) { "DDL missing widgets table" }
                    check(ddl.contains("id text NOT NULL")) { "DDL does not map UUID to text" }
                    check(ddl.contains("created_at text")) { "DDL does not map timestamp to text" }
                    check(ddl.contains("data text")) { "DDL does not map Document to text" }

                    // Computed defaults: a parenthesized randomblob() UUID expression and the
                    // CURRENT_TIMESTAMP keyword.
                    check(ddl.contains("randomblob")) { "DDL missing computed uuid4 default" }
                    check(ddl.contains("DEFAULT CURRENT_TIMESTAMP")) { "DDL missing computed now default" }
                },
            ),
            testCoverage = HttpTestType.Only(HttpTestVersion.HTTP_0_X),
        )
    }

    @Test
    fun `mariadb dialect selects the MySql pool, positional placeholders, RETURNING writes, and UPDATE select-back`() {
        serverIntegrationTest(
            model,
            IntegrationTestParams(
                service = "com.example.sqltest#WidgetService",
                additionalSettings = dialectSettings("mariadb"),
                command = { path ->
                    val sql = Files.readString(path.resolve("src/sql.rs"))

                    // MariaDB rides sqlx's MySQL driver: MySqlPool everywhere.
                    check(sql.contains("pool: &::sqlx::MySqlPool")) { "CRUD functions do not take a MySqlPool" }
                    check(sql.contains("pool: ::sqlx::MySqlPool")) { "handlers do not hold a MySqlPool" }
                    check(!sql.contains("::sqlx::PgPool")) { "MariaDB crate still references PgPool" }
                    check(!sql.contains("::sqlx::SqlitePool")) { "MariaDB crate still references SqlitePool" }

                    // MariaDB binds positionally: every placeholder is a bare `?`.
                    check(sql.contains("WHERE id = ?")) { "MariaDB get does not use positional placeholders" }
                    check(!sql.contains("${'$'}1")) { "MariaDB SQL still uses numbered placeholders" }

                    // INSERT and upsert hand the row back through RETURNING * in every dialect,
                    // MariaDB included (supported since 10.5).
                    check(sql.contains("RETURNING *")) { "MariaDB write does not use RETURNING" }

                    // UPDATE cannot use RETURNING on MariaDB: the update hoists the primary-key
                    // bind into a local, runs the UPDATE, then selects the row back.
                    check(sql.contains("SELECT * FROM widgets WHERE id = ?")) { "MariaDB update SELECT-back missing" }
                    check(sql.contains("let pk_id = ")) { "MariaDB primary-key bind is not hoisted into a local" }

                    // The upsert uses ON DUPLICATE KEY UPDATE with VALUES(col) for the incoming row.
                    check(sql.contains("ON DUPLICATE KEY UPDATE")) { "MariaDB upsert clause missing" }
                    check(sql.contains("name = VALUES(name)")) { "MariaDB upsert does not reference VALUES(col)" }
                    check(sql.contains("COALESCE(VALUES(tier), tier)")) {
                        "MariaDB upsert does not COALESCE optional columns onto the existing row"
                    }
                    check(!sql.contains("ON CONFLICT")) { "MariaDB upsert uses Postgres/SQLite syntax" }

                    // The sqlx dependency activates the MySQL driver feature only: sqlx has no
                    // MariaDB driver of its own.
                    val manifest = Files.readString(path.resolve("Cargo.toml"))
                    check(manifest.contains("\"mysql\"")) { "Cargo.toml does not activate the mysql driver feature" }
                    check(!manifest.contains("\"sqlite\"")) { "Cargo.toml activates the wrong driver feature" }
                    check(!manifest.contains("\"postgres\"")) { "Cargo.toml activates the wrong driver feature" }

                    // The committed DDL is MariaDB-flavored: char(36) UUIDs, datetime, and the
                    // MariaDB computed-default expressions.
                    val ddl = Files.readString(path.resolve("schema.sql"))
                    check(ddl.contains("CREATE TABLE widgets")) { "DDL missing widgets table" }
                    check(ddl.contains("char(36)")) { "DDL does not map UUID to char(36)" }
                    check(ddl.contains("datetime")) { "DDL does not map timestamp to datetime" }
                    check(ddl.contains("DEFAULT (UUID_v4())")) { "DDL missing computed uuid4 default" }
                    check(ddl.contains("DEFAULT CURRENT_TIMESTAMP")) { "DDL missing computed now default" }
                },
            ),
            testCoverage = HttpTestType.Only(HttpTestVersion.HTTP_0_X),
        )
    }

    @Test
    fun `dialect names resolve case-insensitively, and unknown dialects fail loudly`() {
        check(SqlRuntimeDialect.fromName("postgres") == SqlRuntimeDialect.POSTGRES)
        check(SqlRuntimeDialect.fromName("PostgreSQL") == SqlRuntimeDialect.POSTGRES)
        check(SqlRuntimeDialect.fromName("sqlite") == SqlRuntimeDialect.SQLITE)
        check(SqlRuntimeDialect.fromName("SQLITE") == SqlRuntimeDialect.SQLITE)
        check(SqlRuntimeDialect.fromName("mariadb") == SqlRuntimeDialect.MARIADB)
        check(SqlRuntimeDialect.fromName("MariaDB") == SqlRuntimeDialect.MARIADB)

        val failure = assertThrows<CodegenException> { SqlRuntimeDialect.fromName("oracle") }
        check(failure.message!!.contains("unsupported SQL dialect `oracle`")) {
            "unknown-dialect error does not name the dialect: ${failure.message}"
        }

        // MySQL is gone: MariaDB replaced it as the first-class dialect, so the old name fails
        // loudly instead of silently resolving.
        assertThrows<CodegenException> { SqlRuntimeDialect.fromName("mysql") }

        // The setting flows through codegen too: an unknown dialect aborts the build with a
        // CodegenException rather than silently falling back to the default.
        val codegenFailure =
            assertThrows<MultiVersionTestFailure> {
                serverIntegrationTest(
                    model,
                    IntegrationTestParams(
                        service = "com.example.sqltest#WidgetService",
                        additionalSettings = dialectSettings("oracle"),
                        command = { _ -> },
                    ),
                    testCoverage = HttpTestType.Only(HttpTestVersion.HTTP_0_X),
                )
            }
        val cause = codegenFailure.failures.first().exception
        check(cause is CodegenException && cause.message!!.contains("unsupported SQL dialect")) {
            "codegen did not fail loudly on the unknown dialect: ${cause.message}"
        }
    }

    @Test
    fun `invalid SQL identifiers fail loudly at model load and at codegen time`() {
        val badModelText =
            """
            ${'$'}version: "2.0"

            namespace com.example.sqltest

            use aws.protocols#restJson1
            use smithy.api#http
            use smithy.sql#crud
            use smithy.sql#serverDefault
            use smithy.sql#table

            @pattern("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
            string Id

            @table(name: "widgets; DROP TABLE widgets")
            structure Widget {
                @required
                @serverDefault({ value: "uuid4" })
                id: Id

                @required
                name: String
            }

            structure CreateWidgetInput {
                @required
                name: String
            }

            @crud(name: "widgets; DROP TABLE widgets", mode: "create")
            operation CreateWidget {
                input: CreateWidgetInput
                output: Widget
            }

            @restJson1
            service WidgetService {
                version: "2023-01-01",
                operations: [CreateWidget]
            }

            apply CreateWidget @http(method: "POST", uri: "/widgets")
            """

        // 1. Model loading fails loudly: the `SqlModelValidator` registered by the smithy-sql jar
        // reports the identifier as an ERROR event, so assembling with validation throws.
        val loadError = assertThrows<ValidatedResultException> { badModelText.asSmithyModel() }
        check(loadError.message!!.contains("not a valid SQL identifier")) {
            "load-time error does not mention the invalid identifier: ${loadError.message}"
        }

        // 2. Codegen fails loudly even when model validation is disabled: the decorator wraps the
        // planner failure in a CodegenException, which the integration harness reports per HTTP
        // version. Generated queries interpolate table and column names directly into the SQL
        // text, so a hostile identifier must never reach codegen.
        val badModel = badModelText.asSmithyModel(disableValidation = true)
        val codegenFailure =
            assertThrows<MultiVersionTestFailure> {
                serverIntegrationTest(
                    badModel,
                    IntegrationTestParams(service = "com.example.sqltest#WidgetService"),
                )
            }
        val cause = codegenFailure.failures.first().exception
        check(cause is CodegenException) { "expected a CodegenException, got ${cause::class.qualifiedName}" }
        check(cause.message!!.contains("failed to plan the SQL schema")) {
            "codegen error does not name the SQL planning failure: ${cause.message}"
        }
        check(cause.cause!!.message!!.contains("not a valid SQL identifier")) {
            "codegen error does not carry the planner's identifier issue: ${cause.cause!!.message}"
        }
    }
}