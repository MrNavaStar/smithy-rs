/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.rust.codegen.sql

import software.amazon.smithy.codegen.core.Symbol
import software.amazon.smithy.model.shapes.OperationShape
import software.amazon.smithy.model.shapes.StructureShape
import software.amazon.smithy.rust.codegen.core.rustlang.RustWriter
import software.amazon.smithy.rust.codegen.core.rustlang.rustTemplate
import software.amazon.smithy.rust.codegen.core.util.orNull
import software.amazon.smithy.rust.codegen.server.smithy.ServerCodegenContext
import software.amazon.smithy.sql.SqlColumn
import software.amazon.smithy.sql.SqlForeignKey
import software.amazon.smithy.sql.SqlSchema
import software.amazon.smithy.sql.SqlTable
import software.amazon.smithy.sql.ValueKind
import software.amazon.smithy.sql.traits.CrudMode

/**
 * Render the generated CRUD functions for every table (and every CRUD operation that needs a
 * table-specific insert/upsert/update):
 *
 * - `get_<table>` / `delete_<table>` — one per table, keyed by its primary key columns.
 * - `list_by_<fk column>` — one per foreign key, generated on the child table.
 * - `insert_<table>` — from a `create` CRUD operation.
 * - `upsert_<table>` — from an `upsert` CRUD operation.
 * - `update_<table>` — from an `update` CRUD operation (dynamic patch via `sqlx::QueryBuilder`).
 *
 * Everything is rendered for [dialect]: the connection pool type, the bind-placeholder syntax,
 * the upsert clause spelling, and whether the write returns the row through `RETURNING` (Postgres
 * and SQLite) or by writing and then selecting the row back by primary key (MySQL, which has no
 * `RETURNING`).
 */
fun renderCrudFunctions(
    writer: RustWriter,
    codegenContext: ServerCodegenContext,
    schema: SqlSchema,
    dialect: SqlRuntimeDialect,
) {
    val tablesByName = schema.tables.associateBy { it.name }

    for (table in schema.tables) {
        renderGetFunction(writer, table, dialect)
        renderDeleteFunction(writer, table, dialect)
    }

    val usedListNames = mutableSetOf<String>()
    for (table in schema.tables) {
        for (fk in table.foreignKeys) {
            renderListByForeignKey(writer, table, fk, usedListNames, dialect)
        }
    }

    for (crudOp in schema.crudOperations) {
        val table =
            tablesByName[crudOp.tableName]
                ?: failLoudly("CRUD operation `${crudOp.operationId}` targets unknown table `${crudOp.tableName}`")
        val operation = codegenContext.model.expectShape(crudOp.operationId, OperationShape::class.java)
        val inputStruct =
            codegenContext.model.expectShape(operation.input.get(), StructureShape::class.java)
        val inputSymbol = codegenContext.symbolProvider.toSymbol(inputStruct)

        when (crudOp.mode) {
            CrudMode.CREATE ->
                renderInsertFunction(
                    writer,
                    codegenContext,
                    table,
                    inputSymbol,
                    inputStruct,
                    crudOp.operationId.name,
                    dialect,
                )
            CrudMode.UPSERT ->
                renderUpsertFunction(writer, codegenContext, table, inputSymbol, inputStruct, dialect)
            CrudMode.UPDATE ->
                renderUpdateFunction(writer, codegenContext, table, inputSymbol, inputStruct, dialect)
            CrudMode.GET -> Unit // get functions are generated once per table above
        }
    }
}

/** The primary key columns of [table], in primary key order. */
internal fun pkColumns(table: SqlTable): List<SqlColumn> =
    table.primaryKeys.map { pkName ->
        table.columns.find { it.name == pkName }
            ?: failLoudly("primary key column `$pkName` is not a column of table `${table.name}`")
    }

/**
 * The Rust local name the MySQL generators hoist a primary-key bind expression into, so the same
 * value can be bound to both the write statement and the follow-up `SELECT` that reads the row back.
 * Column names are validated to `^[a-z_][a-z0-9_]*$`, so `pk_<name>` is always a reserved-word-free
 * identifier that cannot collide with anything else in the generated function.
 */
private fun pkLocalName(column: SqlColumn): String = "pk_${column.name}"

private fun renderGetFunction(
    writer: RustWriter,
    table: SqlTable,
    dialect: SqlRuntimeDialect,
) {
    val fnName = "get_${sqlSnakeCase(table.name)}"
    val rowStruct = rowStructName(table)
    val pks = pkColumns(table)
    val params = pks.joinToString(", ") { "${rowFieldName(it)}: ${rowFieldType(it)}" }
    val where = pks.withIndex().joinToString(" AND ") { (i, column) -> "${column.name} = ${dialect.placeholder(i + 1)}" }
    val binds = pks.joinToString("") { "\n            .bind(${rowFieldName(it)})" }
    writer.rustTemplate(
        """
        /// Fetch the row for the `${table.name}` table by primary key, or `None` when no such row exists.
        pub async fn $fnName(
            pool: &${dialect.poolType},
            $params,
        ) -> ::std::result::Result<::std::option::Option<$rowStruct>, CrudError> {
            ::sqlx::query_as::<_, $rowStruct>("SELECT * FROM ${table.name} WHERE $where")$binds
                .fetch_optional(pool)
                .await
                .map_err(CrudError::Sql)
        }
        """,
    )
}

private fun renderDeleteFunction(
    writer: RustWriter,
    table: SqlTable,
    dialect: SqlRuntimeDialect,
) {
    val fnName = "delete_${sqlSnakeCase(table.name)}"
    val pks = pkColumns(table)
    val params = pks.joinToString(", ") { "${rowFieldName(it)}: ${rowFieldType(it)}" }
    val where = pks.withIndex().joinToString(" AND ") { (i, column) -> "${column.name} = ${dialect.placeholder(i + 1)}" }
    val binds = pks.joinToString("") { "\n            .bind(${rowFieldName(it)})" }
    writer.rustTemplate(
        """
        /// Delete the row for the `${table.name}` table by primary key; returns `true` when a row was deleted.
        pub async fn $fnName(
            pool: &${dialect.poolType},
            $params,
        ) -> ::std::result::Result<bool, CrudError> {
            ::sqlx::query("DELETE FROM ${table.name} WHERE $where")$binds
                .execute(pool)
                .await
                .map(|result| result.rows_affected() > 0)
                .map_err(CrudError::Sql)
        }
        """,
    )
}

private fun renderListByForeignKey(
    writer: RustWriter,
    table: SqlTable,
    fk: SqlForeignKey,
    usedNames: MutableSet<String>,
    dialect: SqlRuntimeDialect,
) {
    val fnName = "list_by_${sqlSnakeCase(fk.column)}"
    if (!usedNames.add(fnName)) {
        failLoudly(
            "duplicate list function name `$fnName`: foreign key column `${fk.column}` of table " +
                "`${table.name}` collides with another foreign key of the same column name",
        )
    }
    val column =
        table.columns.find { it.name == fk.column }
            ?: failLoudly("foreign key column `${fk.column}` is not a column of table `${table.name}`")
    val rowStruct = rowStructName(table)
    writer.rustTemplate(
        """
        /// List rows of the `${table.name}` table whose `${fk.column}` column references the given value.
        pub async fn $fnName(
            pool: &${dialect.poolType},
            ${rowFieldName(column)}: ${rowFieldType(column)},
        ) -> ::std::result::Result<::std::vec::Vec<$rowStruct>, CrudError> {
            ::sqlx::query_as::<_, $rowStruct>("SELECT * FROM ${table.name} WHERE ${fk.column} = ${dialect.placeholder(1)}")
                .bind(${rowFieldName(column)})
                .fetch_all(pool)
                .await
                .map_err(CrudError::Sql)
        }
        """,
    )
}

/**
 * A column that participates in an INSERT: either bound from the input, or filled with a
 * Rust-generated value for a computed server default.
 */
private data class InsertColumn(val column: SqlColumn, val bindExpr: String)

/**
 * Decide the INSERT column list for [table] given [inputColumns]:
 *
 * - columns present in the input are bound from it;
 * - columns with a computed default (`uuid4`/`now`) are included with a Rust-generated value;
 * - columns with a literal server default are omitted so the database DEFAULT applies;
 * - remaining nullable columns are omitted (NULL via the database default);
 * - a required column that is absent from the input with no default is a build failure.
 */
private fun resolveInsertColumns(
    table: SqlTable,
    inputColumns: Map<String, ResolvedColumn>,
    codegenContext: ServerCodegenContext,
    context: String,
): List<InsertColumn> {
    val columns = mutableListOf<InsertColumn>()
    for (column in table.columns) {
        val rc = inputColumns[column.name]
        val computed = column.computedDefault.orNull()
        when {
            rc != null ->
                columns +=
                    InsertColumn(
                        column,
                        bindExpr(rc, fieldHasAsString(rc.leafMember, codegenContext.model)),
                    )
            computed == "uuid4" -> columns += InsertColumn(column, "::uuid::Uuid::new_v4()")
            computed == "now" -> columns += InsertColumn(column, "::chrono::Utc::now()")
            computed != null ->
                failLoudly(
                    "unsupported computed server default `$computed` on column `${column.name}` of table " +
                        "`${table.name}`",
                )
            column.defaultLiteral.orNull() != null -> Unit // the database DEFAULT applies
            column.isNullable -> Unit // NULL via the database default
            else ->
                failLoudly(
                    "required column `${column.name}` of table `${table.name}` is absent from the input with no " +
                        "default ($context)",
                )
        }
    }
    return columns
}

/**
 * MySQL has no `RETURNING`, so a write that must hand back the stored row instead hoists each
 * primary-key bind expression into a `let pk_<col>` local, binds that local to the write statement,
 * and then `SELECT`s the row back by primary key. This returns the row exactly as the database
 * stored it (honoring column defaults and triggers) at the cost of a second round trip.
 *
 * Returns the hoisted `let` statements (one per primary key, in primary-key order) and a map from
 * primary-key column name to its local name. Fails the build if a primary-key column is not part of
 * the write, since the row could not be selected back without it.
 */
private fun mysqlPkHoist(
    table: SqlTable,
    insertColumns: List<InsertColumn>,
): Pair<String, Map<String, String>> {
    val pks = pkColumns(table)
    val byName = insertColumns.associateBy { it.column.name }
    val missing = pks.map { it.name }.filter { it !in byName }
    if (missing.isNotEmpty()) {
        failLoudly(
            "the MySQL generators read a written row back by primary key, but primary key column(s) " +
                "${missing.joinToString(", ")} of table `${table.name}` are not part of the write",
        )
    }
    val lets =
        pks.joinToString("\n        ") { column ->
            "let ${pkLocalName(column)} = ${byName.getValue(column.name).bindExpr};"
        }
    val locals = pks.associate { it.name to pkLocalName(it) }
    return lets to locals
}

/**
 * The trailing `SELECT` that reads a just-written row back by primary key, for dialects without
 * `RETURNING`. [locals] maps each primary-key column to its hoisted local; the `WHERE` and the
 * binds are both emitted in primary-key order so the positional placeholders line up.
 */
private fun mysqlSelectBack(
    table: SqlTable,
    rowStruct: String,
    locals: Map<String, String>,
): String {
    val pks = pkColumns(table)
    val where = pks.joinToString(" AND ") { "${it.name} = ${MYSQL_PLACEHOLDER}" }
    val binds = pks.joinToString("") { "\n            .bind(${locals.getValue(it.name)})" }
    return """
        ::sqlx::query_as::<_, $rowStruct>("SELECT * FROM ${table.name} WHERE $where")$binds
            .fetch_one(pool)
            .await
            .map_err(CrudError::Sql)
    """
}

// MySQL binds positionally, so every placeholder in a statement is the same marker.
private const val MYSQL_PLACEHOLDER = "?"

private fun renderInsertFunction(
    writer: RustWriter,
    codegenContext: ServerCodegenContext,
    table: SqlTable,
    inputSymbol: Symbol,
    inputStruct: StructureShape,
    opName: String,
    dialect: SqlRuntimeDialect,
) {
    val fnName = "insert_${sqlSnakeCase(table.name)}"
    val rowStruct = rowStructName(table)
    val inputColumns = resolveInputColumns(codegenContext, table, inputStruct)
    val insertColumns = resolveInsertColumns(table, inputColumns, codegenContext, "operation `$opName`")
    val columnList = insertColumns.joinToString(", ") { it.column.name }
    val placeholders = insertColumns.indices.joinToString(", ") { dialect.placeholder(it + 1) }

    val mysql = dialect == SqlRuntimeDialect.MYSQL
    val pkNames = table.primaryKeys.toSet()
    var hoist = ""
    var locals: Map<String, String> = emptyMap()
    if (mysql) {
        val (lets, pkLocals) = mysqlPkHoist(table, insertColumns)
        hoist = "$lets\n        "
        locals = pkLocals
    }
    // For MySQL the primary-key columns bind their hoisted local (reused by the SELECT-back); every
    // other column binds its expression directly.
    val binds =
        insertColumns.joinToString("") { insertColumn ->
            val expr = if (mysql) locals[insertColumn.column.name] ?: insertColumn.bindExpr else insertColumn.bindExpr
            "\n            .bind($expr)"
        }

    val body =
        if (mysql) {
            """
            ::sqlx::query("INSERT INTO ${table.name} ($columnList) VALUES ($placeholders)")$binds
                .execute(pool)
                .await
                .map_err(CrudError::Sql)?;
            ${mysqlSelectBack(table, rowStruct, locals)}
            """
        } else {
            """
            ::sqlx::query_as::<_, $rowStruct>(
                "INSERT INTO ${table.name} ($columnList) VALUES ($placeholders) RETURNING *",
            )$binds
                .fetch_one(pool)
                .await
                .map_err(CrudError::Sql)
            """
        }

    writer.rustTemplate(
        """
        /// Insert a new row into the `${table.name}` table and return it.
        pub async fn $fnName(
            pool: &${dialect.poolType},
            input: &#{input},
        ) -> ::std::result::Result<$rowStruct, CrudError> {
        $hoist$body
        }
        """,
        "input" to inputSymbol,
    )
}

private fun renderUpsertFunction(
    writer: RustWriter,
    codegenContext: ServerCodegenContext,
    table: SqlTable,
    inputSymbol: Symbol,
    inputStruct: StructureShape,
    dialect: SqlRuntimeDialect,
) {
    val fnName = "upsert_${sqlSnakeCase(table.name)}"
    val rowStruct = rowStructName(table)
    val inputColumns = resolveInputColumns(codegenContext, table, inputStruct)
    val pkNames = table.primaryKeys.toSet()

    val insertColumns =
        resolveInsertColumns(table, inputColumns, codegenContext, "operation `upsert`").map { insertColumn ->
            if (insertColumn.column.name !in pkNames) {
                return@map insertColumn
            }
            // The conflict key must be a plain UUID, never an `Option`: when the input omits the
            // id, generate a fresh one (a fresh id can never conflict, so the statement inserts).
            val rc = inputColumns[insertColumn.column.name]
            if (rc != null && rc.column.kind == ValueKind.UUID && rc.optional) {
                insertColumn.copy(
                    bindExpr =
                        bindExpr(rc, fieldHasAsString(rc.leafMember, codegenContext.model)) +
                            ".unwrap_or_else(::uuid::Uuid::new_v4)",
                )
            } else {
                insertColumn
            }
        }
    val columnList = insertColumns.joinToString(", ") { it.column.name }
    val placeholders = insertColumns.indices.joinToString(", ") { dialect.placeholder(it + 1) }

    // DO UPDATE SET: every input column except the conflict key and computed defaults. Required
    // columns take the incoming value outright; optional columns fall back to the existing value
    // (COALESCE) so an omitted member patches nothing. The incoming value is `EXCLUDED.<col>` on
    // Postgres and SQLite and `VALUES(<col>)` on MySQL; the existing row's value is
    // `<table>.<col>` on Postgres and SQLite and the bare column on MySQL.
    val setEntries =
        table.columns.filter { column ->
            val rc = inputColumns[column.name]
            rc != null && column.name !in pkNames && column.computedDefault.orNull() == null
        }.joinToString(", ") { column ->
            val rc = inputColumns.getValue(column.name)
            if (rc.optional) {
                "${column.name} = COALESCE(${dialect.excludedRef(column.name)}, ${dialect.currentRef(table.name, column.name)})"
            } else {
                "${column.name} = ${dialect.excludedRef(column.name)}"
            }
        }

    val returning = if (dialect.supportsReturning) " RETURNING *" else ""
    // One Rust string literal: Rust cannot `+` two `&str` literals, and the SQL is built entirely
    // from Kotlin-side interpolation anyway.
    val upsertSql =
        "INSERT INTO ${table.name} ($columnList) VALUES ($placeholders) " +
            dialect.upsertClause(table.name, table.primaryKeys, setEntries) +
            returning

    val mysql = dialect == SqlRuntimeDialect.MYSQL
    var hoist = ""
    var locals: Map<String, String> = emptyMap()
    if (mysql) {
        val (lets, pkLocals) = mysqlPkHoist(table, insertColumns)
        hoist = "$lets\n        "
        locals = pkLocals
    }
    val binds =
        insertColumns.joinToString("") { insertColumn ->
            val expr = if (mysql) locals[insertColumn.column.name] ?: insertColumn.bindExpr else insertColumn.bindExpr
            "\n            .bind($expr)"
        }

    val body =
        if (mysql) {
            """
            ::sqlx::query("$upsertSql")$binds
                .execute(pool)
                .await
                .map_err(CrudError::Sql)?;
            ${mysqlSelectBack(table, rowStruct, locals)}
            """
        } else {
            """
            ::sqlx::query_as::<_, $rowStruct>(
                "$upsertSql",
            )$binds
                .fetch_one(pool)
                .await
                .map_err(CrudError::Sql)
            """
        }

    writer.rustTemplate(
        """
        /// Insert or update the row for the `${table.name}` table, matching on its primary key.
        pub async fn $fnName(
            pool: &${dialect.poolType},
            input: &#{input},
        ) -> ::std::result::Result<$rowStruct, CrudError> {
        $hoist$body
        }
        """,
        "input" to inputSymbol,
    )
}

/**
 * The bind expression for an UPDATE patch column, reading the borrowed inner value `value` out of
 * an `if let Some(value) = &<field>` binding.
 */
private fun patchBindExpr(rc: ResolvedColumn, asStr: Boolean): String =
    when (rc.column.kind) {
        ValueKind.UUID -> "parse_uuid(value.as_str())?"
        ValueKind.STRING -> if (asStr) "value.as_str().to_owned()" else "value.clone()"
        ValueKind.INTEGER, ValueKind.LONG, ValueKind.BOOLEAN, ValueKind.FLOAT, ValueKind.DOUBLE -> "*value"
        ValueKind.TIMESTAMP -> "smithy_to_chrono(value)?"
        ValueKind.JSON -> "document_to_value(value)"
        ValueKind.BLOB -> "value.clone()"
    }

private fun renderUpdateFunction(
    writer: RustWriter,
    codegenContext: ServerCodegenContext,
    table: SqlTable,
    inputSymbol: Symbol,
    inputStruct: StructureShape,
    dialect: SqlRuntimeDialect,
) {
    val fnName = "update_${sqlSnakeCase(table.name)}"
    val rowStruct = rowStructName(table)
    val inputColumns = resolveInputColumns(codegenContext, table, inputStruct)
    val pkNames = table.primaryKeys.toSet()
    val pks = pkColumns(table)

    // Patch columns: input columns minus the primary key. Optional members are only set when the
    // input actually carries them; required members are always set.
    val patchBlocks =
        table.columns.filter { column ->
            inputColumns.containsKey(column.name) && column.name !in pkNames
        }.joinToString("\n") { column ->
            val rc = inputColumns.getValue(column.name)
            val asStr = fieldHasAsString(rc.leafMember, codegenContext.model)
            val setAnyGuard = "if set_any { query.push(\", \"); }\n                "
            if (rc.optional) {
                """
                if let Some(value) = &${rc.fieldPath} {
                    ${setAnyGuard}query.push("${column.name} = ");
                    query.push_bind(${patchBindExpr(rc, asStr)});
                    set_any = true;
                }
                """
            } else {
                """
                ${setAnyGuard}query.push("${column.name} = ");
                query.push_bind(${bindExpr(rc, asStr)});
                set_any = true;
                """
            }
        }

    if (dialect.supportsReturning) {
        // Postgres and SQLite: a single UPDATE ... RETURNING * round trip. When no member is
        // present the UPDATE would have an empty SET clause, so the current row is selected
        // instead and returned unchanged.
        val whereBinds =
            pks.withIndex().joinToString("") { (i, column) ->
                val rc =
                    inputColumns[column.name]
                        ?: failLoudly(
                            "primary key column `${column.name}` of table `${table.name}` is absent from the update " +
                                "input",
                        )
                val andGuard = if (i > 0) "query.push(\" AND \");\n            " else ""
                "${andGuard}query.push(\"${column.name} = \");\n            query.push_bind(${bindExpr(rc, fieldHasAsString(rc.leafMember, codegenContext.model))});"
            }

        val selectWhere = pks.withIndex().joinToString(" AND ") { (i, column) -> "${column.name} = ${dialect.placeholder(i + 1)}" }
        val selectBinds =
            pks.joinToString("") { column ->
                val rc =
                    inputColumns[column.name]
                        ?: failLoudly(
                            "primary key column `${column.name}` of table `${table.name}` is absent from the update " +
                                "input",
                        )
                "\n            .bind(${bindExpr(rc, fieldHasAsString(rc.leafMember, codegenContext.model))})"
            }

        writer.rustTemplate(
            """
            /// Patch the row for the `${table.name}` table: only the members present in [input] are updated.
            /// When no member is present, the current row is returned unchanged.
            pub async fn $fnName(
                pool: &${dialect.poolType},
                input: &#{input},
            ) -> ::std::result::Result<$rowStruct, CrudError> {
                let mut query = ::sqlx::QueryBuilder::new("UPDATE ${table.name} SET ");
                let mut set_any = false;
                $patchBlocks
                if !set_any {
                    // Nothing to patch: return the current row.
                    let row = ::sqlx::query_as::<_, $rowStruct>(
                        "SELECT * FROM ${table.name} WHERE $selectWhere",
                    )$selectBinds
                        .fetch_one(pool)
                        .await
                        .map_err(CrudError::Sql)?;
                    return Ok(row);
                }
                query.push(" WHERE ");
                $whereBinds
                query.push(" RETURNING *");
                let row = query
                    .build_query_as::<$rowStruct>()
                    .fetch_one(pool)
                    .await
                    .map_err(CrudError::Sql)?;
                Ok(row)
            }
            """,
            "input" to inputSymbol,
        )
    } else {
        // MySQL: no RETURNING, so hoist the primary-key binds, run the UPDATE (skipped when there
        // is nothing to patch, since an empty SET clause is invalid), then select the row back.
        val hoist =
            pks.joinToString("\n        ") { column ->
                val rc =
                    inputColumns[column.name]
                        ?: failLoudly(
                            "primary key column `${column.name}` of table `${table.name}` is absent from the update " +
                                "input",
                        )
                "let ${pkLocalName(column)} = ${bindExpr(rc, fieldHasAsString(rc.leafMember, codegenContext.model))};"
            }
        val whereBinds =
            pks.withIndex().joinToString("") { (i, column) ->
                val andGuard = if (i > 0) "query.push(\" AND \");\n            " else ""
                "${andGuard}query.push(\"${column.name} = \");\n            query.push_bind(${pkLocalName(column)});"
            }
        val selectBack = mysqlSelectBack(table, rowStruct, pks.associate { it.name to pkLocalName(it) })

        writer.rustTemplate(
            """
            /// Patch the row for the `${table.name}` table: only the members present in [input] are updated.
            /// When no member is present, the current row is returned unchanged.
            pub async fn $fnName(
                pool: &${dialect.poolType},
                input: &#{input},
            ) -> ::std::result::Result<$rowStruct, CrudError> {
            $hoist
                let mut query = ::sqlx::QueryBuilder::new("UPDATE ${table.name} SET ");
                let mut set_any = false;
                $patchBlocks
                if set_any {
                    query.push(" WHERE ");
                    $whereBinds
                    query
                        .build()
                        .execute(pool)
                        .await
                        .map_err(CrudError::Sql)?;
                }
                $selectBack
            }
            """,
            "input" to inputSymbol,
        )
    }
}