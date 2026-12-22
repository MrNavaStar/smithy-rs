/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.rust.codegen.sql

import software.amazon.smithy.rust.codegen.server.smithy.ServerRustSettings
import software.amazon.smithy.sql.ddl.MariaDbDialect
import software.amazon.smithy.sql.ddl.PostgresDialect
import software.amazon.smithy.sql.ddl.SqlDialect
import software.amazon.smithy.sql.ddl.SqliteDialect

/**
 * The database backend the generated `sql` module targets. Everything that differs between
 * databases — the connection pool type, the sqlx Cargo features, bind-placeholder syntax, the
 * upsert clause spelling, whether `UPDATE ... RETURNING` is available, and the DDL dialect — is
 * captured here so the generators stay dialect-agnostic.
 *
 * Selected with the `dialect` setting under `customizationConfig.sql` in the build's
 * smithy-build configuration; the default is [POSTGRES].
 */
enum class SqlRuntimeDialect(
    /** The Rust type of the connection pool every generated function takes. */
    val poolType: String,
    /** The sqlx Cargo feature that enables this database's driver. */
    val databaseFeature: String,
    /** Human-readable database name, used in generated documentation. */
    val poolDocName: String,
    /** The DDL dialect (from the smithy repo) used to emit the committed `schema.sql`. */
    val ddlDialect: SqlDialect,
) {
    // sqlx has no MariaDB driver, so MariaDB rides on sqlx's MySQL driver: the `mysql` Cargo
    // feature, `::sqlx::MySqlPool`, and positional `?` placeholders all work against a MariaDB
    // server. Only the SQL syntax (DDL, upsert clause) and the documentation are MariaDB-specific.
    POSTGRES("::sqlx::PgPool", "postgres", "Postgres", PostgresDialect()),
    SQLITE("::sqlx::SqlitePool", "sqlite", "SQLite", SqliteDialect()),
    MARIADB("::sqlx::MySqlPool", "mysql", "MariaDB", MariaDbDialect()),
    ;

    /**
     * The sqlx features the generated crate activates: the runtime, type mappings, and derive
     * macros are common, plus this dialect's driver feature. The `json` feature provides
     * `serde_json::Value` support for all three databases (Postgres JSON/JSONB, MariaDB JSON,
     * SQLite TEXT), so it stays on everywhere.
     */
    val sqlxFeatures: Set<String> =
        setOf("runtime-tokio", "uuid", "chrono", "json", "macros") + databaseFeature

    /**
     * The placeholder for the [index]-th (1-based) bound parameter. Postgres and SQLite use
     * numbered placeholders (`$1`, `$2`, ...); MariaDB uses positional `?` markers, which sqlx
     * binds in the order the `.bind()` calls appear. (SQLite also accepts `?`, but `$N` is what
     * the sqlx SQLite driver is written around and what its `QueryBuilder` emits for the numbered
     * form, so raw SQL stays consistent with it.)
     */
    fun placeholder(index: Int): String = if (this == MARIADB) "?" else "${'$'}$index"

    /** The placeholder list for [count] parameters, e.g. `$1, $2` or `?, ?`. */
    fun placeholders(count: Int): String = (1..count).joinToString(", ") { placeholder(it) }

    /**
     * True when `UPDATE` can append `RETURNING *` (Postgres and SQLite do; MariaDB does not —
     * MariaDB's `RETURNING` covers `INSERT`, `REPLACE`, and `DELETE`, but not `UPDATE`). The
     * MariaDB update generator falls back to writing the row and then selecting it back by
     * primary key.
     *
     * `INSERT`/`upsert` always return their row through `RETURNING *` in every dialect: Postgres
     * and SQLite natively, MariaDB since 10.5 (the computed-default expressions in the committed
     * DDL require 11.7+ anyway), and on MariaDB's conflict path `RETURNING` yields the updated
     * row, which is what the upsert contract promises.
     *
     * This is a getter, not an initializer: an enum-entry property initializer cannot reference a
     * sibling entry that has not been constructed yet.
     */
    val supportsUpdateReturning: Boolean
        get() = this != MARIADB

    /**
     * The reference to the row being inserted/updated in an upsert's update clause: the
     * `EXCLUDED` pseudo-table for Postgres and SQLite, the `VALUES(col)` function for MariaDB.
     */
    fun excludedRef(column: String): String = if (this == MARIADB) "VALUES($column)" else "EXCLUDED.$column"

    /**
     * The reference to the existing row's column in an upsert's update clause: table-qualified for
     * Postgres and SQLite, bare for MariaDB (an unqualified column on the right-hand side of
     * `ON DUPLICATE KEY UPDATE` reads the current row's value).
     */
    fun currentRef(table: String, column: String): String =
        if (this == MARIADB) column else "$table.$column"

    /**
     * The conflict-handling clause of an upsert, given the table, its primary key columns, and the
     * already-rendered `SET` entries.
     */
    fun upsertClause(table: String, primaryKeys: List<String>, setEntries: String): String =
        if (this == MARIADB) {
            "ON DUPLICATE KEY UPDATE $setEntries"
        } else {
            "ON CONFLICT (${primaryKeys.joinToString(", ")}) DO UPDATE SET $setEntries"
        }

    companion object {
        /** The `customizationConfig` section holding SQL codegen settings. */
        const val SQL_CUSTOMIZATION_KEY = "sql"

        /** The key within the `sql` section that selects the dialect. */
        const val DIALECT_KEY = "dialect"

        /** Resolve a dialect by name (case-insensitive), failing loudly on an unknown name. */
        fun fromName(name: String): SqlRuntimeDialect =
            when (name.lowercase()) {
                "postgres", "postgresql" -> POSTGRES
                "sqlite" -> SQLITE
                "mariadb" -> MARIADB
                else ->
                    failLoudly(
                        "unsupported SQL dialect `$name`; supported dialects: postgres, sqlite, mariadb",
                    )
            }

        /** Read the dialect from `customizationConfig.sql.dialect`, defaulting to Postgres. */
        fun fromSettings(settings: ServerRustSettings): SqlRuntimeDialect {
            val customizationConfig = settings.customizationConfig ?: return POSTGRES
            val sqlConfig = customizationConfig.getObjectMember(SQL_CUSTOMIZATION_KEY).orElse(null) ?: return POSTGRES
            return fromName(sqlConfig.getStringMemberOrDefault(DIALECT_KEY, POSTGRES.name.lowercase()))
        }
    }
}