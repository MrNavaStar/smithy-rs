/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.rust.codegen.sql

import software.amazon.smithy.rust.codegen.core.rustlang.RustWriter
import software.amazon.smithy.rust.codegen.core.rustlang.rustTemplate
import software.amazon.smithy.sql.SqlSchema
import software.amazon.smithy.sql.SqlTable

/** The name of the row struct generated for [table], e.g. `CustomerRow`. */
fun rowStructName(table: SqlTable): String = "${table.shapeId.name}Row"

/**
 * Render a `#[derive(sqlx::FromRow)]` struct for every table in the schema. Field names are the
 * (snake_case) column names, escaped when they collide with Rust keywords; nullable columns become
 * `Option<T>`.
 */
fun renderRowStructs(
    writer: RustWriter,
    schema: SqlSchema,
) {
    for (table in schema.tables) {
        renderRowStruct(writer, table)
    }
}

private fun renderRowStruct(
    writer: RustWriter,
    table: SqlTable,
) {
    val structName = rowStructName(table)
    val fields =
        table.columns.joinToString("\n") { column ->
            val fieldType = rowFieldType(column)
            val renderedType =
                if (column.isNullable) "::std::option::Option<$fieldType>" else fieldType
            "    pub ${rowFieldName(column)}: $renderedType,"
        }
    writer.rustTemplate(
        """
        /// A database row for the `${table.name}` table.
        ##[derive(Debug, Clone, sqlx::FromRow)]
        pub struct $structName {
        $fields
        }
        """,
    )
}