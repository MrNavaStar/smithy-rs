/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.rust.codegen.sql

import software.amazon.smithy.codegen.core.CodegenException
import software.amazon.smithy.model.Model
import software.amazon.smithy.model.shapes.MemberShape
import software.amazon.smithy.model.shapes.StructureShape
import software.amazon.smithy.rust.codegen.core.rustlang.RustReservedWords
import software.amazon.smithy.rust.codegen.core.util.orNull
import software.amazon.smithy.rust.codegen.server.smithy.ServerCodegenContext
import software.amazon.smithy.sql.SqlColumn
import software.amazon.smithy.sql.SqlTable
import software.amazon.smithy.sql.ValueKind
import software.amazon.smithy.sql.traits.ColumnTrait
import software.amazon.smithy.sql.traits.TableTrait

/**
 * A column resolved to a concrete Rust field path inside an input or output struct, together with
 * the leaf member shape that determines the field's Rust type.
 *
 * @property column the planned SQL column this field maps to
 * @property fieldPath Rust field path relative to the root variable, e.g. `input`, `input.address`,
 *   or `output.email_address`
 * @property leafMember the member shape whose target determines the field's Rust type. For a
 *   top-level member this is the input/output (synthetic) member; for a flattened nested member this
 *   is the real member inside the nested structure (e.g. `Address.city`).
 */
data class ResolvedColumn(
    val column: SqlColumn,
    val fieldPath: String,
    val leafMember: MemberShape,
) {
    /** True when the Rust field at [fieldPath] is an `Option<T>`. */
    val optional: Boolean = !leafMember.isRequired()
}

/** Fail the build loudly with a [CodegenException]. */
fun failLoudly(message: String): Nothing = throw CodegenException(message)

/**
 * Replicates the planner's `SqlNaming.snakeCase` (package-private in the smithy repo) so column-name
 * computation on the codegen side matches the plan exactly.
 *
 * An underscore is inserted before an uppercase letter when the preceding character is lowercase or a
 * digit, or when the following character is lowercase and the preceding character is uppercase. The
 * result is lowercased.
 */
fun sqlSnakeCase(name: String): String {
    val result = StringBuilder(name.length + 4)
    for (i in name.indices) {
        val current = name[i]
        if (current.isUpperCase()) {
            val previous = if (i > 0) name[i - 1] else '\u0000'
            val next = if (i + 1 < name.length) name[i + 1] else '\u0000'
            val splitBefore =
                previous.isLowerCase() ||
                    previous.isDigit() ||
                    (previous.isUpperCase() && next.isLowerCase())
            if (splitBefore && result.isNotEmpty()) {
                result.append('_')
            }
        }
        result.append(current.lowercaseChar())
    }
    return result.toString()
}

/** The Rust field name for [column]: its (already snake_case) name, escaped if it is a Rust keyword. */
fun rowFieldName(column: SqlColumn): String = RustReservedWords.escapeIfNeeded(column.name)

/**
 * The Rust type of the row-struct field backing [column], honoring `@column.sqlType` integer-width
 * overrides (smallint/int2 -> i16, integer/int4 -> i32, bigint/int8 -> i64).
 */
fun rowFieldType(column: SqlColumn): String =
    when (column.kind) {
        ValueKind.UUID -> "::uuid::Uuid"
        ValueKind.STRING -> "::std::string::String"
        ValueKind.INTEGER ->
            when (column.sqlType.orNull()?.lowercase()) {
                "smallint", "int2" -> "i16"
                "bigint", "int8" -> "i64"
                else -> "i32"
            }
        ValueKind.LONG -> "i64"
        ValueKind.BOOLEAN -> "bool"
        ValueKind.FLOAT -> "f32"
        ValueKind.DOUBLE -> "f64"
        ValueKind.TIMESTAMP -> "::chrono::DateTime<::chrono::Utc>"
        ValueKind.JSON -> "::serde_json::Value"
        ValueKind.BLOB -> "::std::vec::Vec<u8>"
    }

/** The `@column` name override on [member], else its snake_case member name. */
private fun columnNameOf(member: MemberShape): String =
    member.getTrait(ColumnTrait::class.java)
        .flatMap { it.name }
        .orElseGet { sqlSnakeCase(member.memberName) }

/** True when [shape] is a structure that the planner flattens into prefixed columns (not a table). */
private fun isFlattenable(model: Model, shapeId: software.amazon.smithy.model.shapes.ShapeId): Boolean {
    val target = model.expectShape(shapeId)
    return target is StructureShape && !target.hasTrait(TableTrait::class.java)
}

/**
 * Resolve every column contributed by [rootMember] (a member of an input/output structure) to a Rust
 * field path under [rootField] (e.g. `input` or `output`).
 *
 * The table shape is the authoritative source for column names and `@column` overrides; the input or
 * output structure is walked in parallel by member name to build field paths and resolve leaf types.
 */
fun resolveColumns(
    codegenContext: ServerCodegenContext,
    table: SqlTable,
    rootMember: MemberShape,
    rootField: String,
): List<ResolvedColumn> {
    val model = codegenContext.model
    val tableShape = model.expectShape(table.shapeId, StructureShape::class.java)
    val tableMember =
        tableShape.getAllMembers()[rootMember.memberName]
            ?: failLoudly(
                "member `${rootMember.memberName}` of `${rootMember.container}` does not correspond to a member of " +
                    "tabled shape `${table.shapeId}`",
            )

    return if (isFlattenable(model, tableMember.target)) {
        val nestedTarget = model.expectShape(tableMember.target, StructureShape::class.java)
        val segment = columnNameOf(tableMember) + "_"
        val memberField = "$rootField.${codegenContext.symbolProvider.toMemberName(rootMember)}"
        walkStructure(codegenContext, table, nestedTarget, segment, memberField, mutableListOf())
    } else {
        val columnName = columnNameOf(tableMember)
        val column =
            table.columns.find { it.name == columnName }
                ?: failLoudly(
                    "no planned column named `$columnName` for member `${tableMember.memberName}` of table " +
                        "`${table.name}`",
                )
        listOf(ResolvedColumn(column, "$rootField.${codegenContext.symbolProvider.toMemberName(rootMember)}", rootMember))
    }
}

/**
 * Resolve every column contributed by the members of [inputStruct], keyed by column name. The values
 * carry the Rust field path and leaf member needed to build INSERT/UPDATE bind expressions.
 */
fun resolveInputColumns(
    codegenContext: ServerCodegenContext,
    table: SqlTable,
    inputStruct: StructureShape,
): Map<String, ResolvedColumn> {
    val resolved = mutableListOf<ResolvedColumn>()
    for (member in inputStruct.getAllMembers().values) {
        resolved += resolveColumns(codegenContext, table, member, "input")
    }
    return resolved.associateBy { it.column.name }
}

/** Recursively walk a flattened structure, emitting one [ResolvedColumn] per leaf member. */
private fun walkStructure(
    codegenContext: ServerCodegenContext,
    table: SqlTable,
    structure: StructureShape,
    prefix: String,
    fieldPath: String,
    out: MutableList<ResolvedColumn>,
): List<ResolvedColumn> {
    val model = codegenContext.model
    for (childMember in structure.getAllMembers().values) {
        val childField = "$fieldPath.${codegenContext.symbolProvider.toMemberName(childMember)}"
        if (isFlattenable(model, childMember.target)) {
            val nestedTarget = model.expectShape(childMember.target, StructureShape::class.java)
            walkStructure(codegenContext, table, nestedTarget, prefix + columnNameOf(childMember) + "_", childField, out)
        } else {
            val columnName = prefix + columnNameOf(childMember)
            val column =
                table.columns.find { it.name == columnName }
                    ?: failLoudly(
                        "no planned column named `$columnName` for member `${childMember.memberName}` of flattened " +
                            "structure `${structure.id}` in table `${table.name}`",
                    )
            out += ResolvedColumn(column, childField, childMember)
        }
    }
    return out
}