/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.rust.codegen.sql

import software.amazon.smithy.codegen.core.Symbol
import software.amazon.smithy.model.Model
import software.amazon.smithy.model.shapes.EnumShape
import software.amazon.smithy.model.shapes.MemberShape
import software.amazon.smithy.model.shapes.ShapeId
import software.amazon.smithy.model.shapes.StringShape
import software.amazon.smithy.model.shapes.StructureShape
import software.amazon.smithy.model.traits.LengthTrait
import software.amazon.smithy.model.traits.PatternTrait
import software.amazon.smithy.rust.codegen.core.rustlang.RustWriter
import software.amazon.smithy.rust.codegen.core.rustlang.rustTemplate
import software.amazon.smithy.rust.codegen.core.util.orNull
import software.amazon.smithy.rust.codegen.server.smithy.ServerCodegenContext
import software.amazon.smithy.sql.SqlColumn
import software.amazon.smithy.sql.SqlTable
import software.amazon.smithy.sql.ValueKind
import software.amazon.smithy.sql.traits.TableTrait

private val BUILTIN_STRING = ShapeId.from("smithy.api#String")
private val STRING_CONSTRAINT_TRAITS = listOf(LengthTrait::class.java, PatternTrait::class.java)

/**
 * True when the Rust value behind [leafMember] exposes an `as_str()` method: an enum, a constrained
 * string (a constraint trait on the member or on the target shape), or a named non-builtin string.
 * A plain, unconstrained builtin `String` does not, and is copied rather than converted.
 */
fun fieldHasAsString(leafMember: MemberShape, model: Model): Boolean {
    val target = model.expectShape(leafMember.target)
    if (target is EnumShape) {
        return true
    }
    if (target is StringShape) {
        val memberConstrained = STRING_CONSTRAINT_TRAITS.any { leafMember.hasTrait(it) }
        val targetConstrained = STRING_CONSTRAINT_TRAITS.any { target.hasTrait(it) }
        return memberConstrained || targetConstrained || target.id != BUILTIN_STRING
    }
    return false
}

/** True when an output field of this column's kind must be rebuilt with `TryFrom` (validated). */
private fun outputNeedsTryFrom(rc: ResolvedColumn, model: Model): Boolean =
    rc.column.kind == ValueKind.STRING && fieldHasAsString(rc.leafMember, model)

/** A `#{name}` template reference for [argName], used to splice a symbol's rendered type into an expression. */
private fun typeRef(argName: String): String = "#{" + argName + "}"

/**
 * Build the Rust expression that produces the value to bind for [rc] in an INSERT/UPDATE statement,
 * reading from the input field at [rc.fieldPath]. The enclosing generated function returns
 * `Result<_, CrudError>`, so fallible conversions (UUID parse, timestamp range) propagate with `?`.
 *
 * [asStr] indicates whether the input field exposes an `as_str()` method (enum / constrained or named
 * string); such fields are bound via `as_str().to_owned()` while plain strings are cloned.
 *
 * [errorMap] is spliced between a fallible conversion and its `?`: empty inside generated CRUD
 * functions (whose error type is [CrudError]), or `.map_err(internal_server_error)` inside
 * operation handlers (whose error type is the operation's generated error enum).
 */
fun bindExpr(rc: ResolvedColumn, asStr: Boolean, errorMap: String = ""): String {
    val field = rc.fieldPath
    fun inner(v: String): Pair<String, Boolean> =
        when (rc.column.kind) {
            ValueKind.UUID -> "parse_uuid($v.as_str())" to true
            ValueKind.STRING -> (if (asStr) "$v.as_str().to_owned()" else "$v.clone()") to false
            ValueKind.INTEGER, ValueKind.LONG, ValueKind.BOOLEAN, ValueKind.FLOAT, ValueKind.DOUBLE ->
                "$v.clone()" to false
            ValueKind.TIMESTAMP -> "smithy_to_chrono(&$v)" to true
            ValueKind.JSON -> "document_to_value(&$v)" to false
            ValueKind.BLOB -> "$v.clone()" to false
        }

    return if (!rc.optional) {
        val (expr, fallible) = inner(field)
        if (fallible) "$expr$errorMap?" else expr
    } else {
        val (expr, fallible) = inner("v")
        if (!fallible && (expr == "v" || expr == "v.clone()")) {
            // The inner value is copied straight through, so clone the Option itself; an identity
            // `clone().map(|v| v.clone())` trips clippy::map_clone.
            "${field}.clone()"
        } else {
            val mapped = "${field}.clone().map(|v| $expr)"
            if (fallible) "$mapped.transpose()$errorMap?" else mapped
        }
    }
}

/**
 * Render the `<op>_output_from_row` conversion function: it takes the row struct by value and builds
 * the operation's output struct, validating each column at the model boundary (UUID/enum/constrained
 * string go through `TryFrom`, timestamps and Documents through dedicated constructors).
 */
fun renderOutputConversion(
    writer: RustWriter,
    codegenContext: ServerCodegenContext,
    opName: String,
    outputStruct: StructureShape,
    table: SqlTable,
    rowStruct: String,
) {
    val fnName = "${sqlSnakeCase(opName)}_output_from_row"
    val outputSymbol = codegenContext.symbolProvider.toSymbol(outputStruct)

    val fieldLines = mutableListOf<String>()
    val templateArgs = mutableListOf<Pair<String, Any>>()
    var argCounter = 0

    for (member in outputStruct.getAllMembers().values) {
        val memberName = codegenContext.symbolProvider.toMemberName(member)
        val target = codegenContext.model.expectShape(member.target)
        val columns = resolveColumns(codegenContext, table, member, "output")

        val init =
            if (target is StructureShape && !target.hasTrait(TableTrait::class.java)) {
                renderNestedStructInit(codegenContext, columns, argCounter, templateArgs)
            } else {
                renderLeafInit(codegenContext, columns.single(), "row", argCounter, templateArgs)
            }
        argCounter += 1
        fieldLines += "            $memberName: $init,"
    }

    val body = fieldLines.joinToString("\n")
    writer.rustTemplate(
        """
        /// Convert a [`$rowStruct`] row into the `#{output}` output struct, validating every column at
        /// the model boundary.
        pub fn $fnName(row: $rowStruct) -> ::std::result::Result<#{output}, CrudError> {
            Ok(#{output} {
        $body
            })
        }
        """,
        "output" to outputSymbol,
        *templateArgs.toTypedArray(),
    )
}

/**
 * Render the initialization expression for a leaf output field backed by a single column. [rootVar] is
 * the row binding (`row` at the top level, or the closure variable inside an `Option::map`).
 */
private fun renderLeafInit(
    codegenContext: ServerCodegenContext,
    rc: ResolvedColumn,
    rootVar: String,
    argIndex: Int,
    templateArgs: MutableList<Pair<String, Any>>,
): String {
    val column = rc.column
    val rowField = "$rootVar.${rowFieldName(column)}"
    val errMap = ".map_err(|e| CrudError::Constraint(e.to_string()))"

    // The conversion that produces the owned inner output value from the owned inner row value `v`.
    // `fallible` marks conversions returning `Result`, which the caller turns into `?` / `.transpose()?`.
    fun inner(v: String): Pair<String, Boolean> =
        when (column.kind) {
            ValueKind.UUID -> {
                val symArg = "symtype${argIndex}_u"
                templateArgs += symArg to outputLeafSymbol(codegenContext, rc)
                "${typeRef(symArg)}::try_from($v.to_string())$errMap" to true
            }
            ValueKind.STRING ->
                if (outputNeedsTryFrom(rc, codegenContext.model)) {
                    val symArg = "symtype${argIndex}_s"
                    templateArgs += symArg to outputLeafSymbol(codegenContext, rc)
                    "${typeRef(symArg)}::try_from($v.clone())$errMap" to true
                } else {
                    "$v.clone()" to false
                }
            ValueKind.TIMESTAMP ->
                "::aws_smithy_types::DateTime::from_secs_and_nanos($v.timestamp(), $v.timestamp_subsec_nanos())" to false
            ValueKind.JSON -> "document_from_value(&$v)" to false
            ValueKind.BLOB -> "::aws_smithy_types::Blob::new($v)" to false
            ValueKind.INTEGER, ValueKind.LONG, ValueKind.FLOAT, ValueKind.DOUBLE ->
                numericOutputExpr(column, v) to false
            ValueKind.BOOLEAN -> "$v" to false
        }

    return if (!rc.optional) {
        val (expr, fallible) = inner(rowField)
        if (fallible) "$expr?" else expr
    } else {
        val (expr, fallible) = inner("v")
        if (!fallible && (expr == "v" || expr == "v.clone()")) {
            // Same clippy::map_clone avoidance as in `bindExpr`: clone the Option directly when the
            // inner value needs no conversion.
            "$rootVar.${rowFieldName(column)}.clone()"
        } else {
            val mapped = "$rootVar.${rowFieldName(column)}.clone().map(|v| $expr)"
            if (fallible) "$mapped.transpose()?" else mapped
        }
    }
}

/**
 * The output-side symbol for a leaf column: the symbol of the member's _target shape_, i.e. the bare
 * (never `Option`-wrapped) type the output member holds — the constrained-shape newtype for validated
 * strings, the enum type for enums, etc. Querying the member shape would wrap optional members in
 * `Option`, but the `.map()` in the conversion already unwraps the row's Option.
 */
private fun outputLeafSymbol(codegenContext: ServerCodegenContext, rc: ResolvedColumn): Symbol =
    codegenContext.constrainedShapeSymbolProvider.toSymbol(codegenContext.model.expectShape(rc.leafMember.target))

/**
 * Numeric row value -> output value. The row field honors `@column.sqlType` integer-width overrides
 * (e.g. smallint -> i16) while the output member is the modeled width (e.g. integer -> i32), so a
 * widening/narrowing `as` cast is emitted when the two disagree.
 */
private fun numericOutputExpr(column: SqlColumn, rowValueExpr: String): String {
    val outputType =
        when (column.kind) {
            ValueKind.INTEGER -> "i32"
            ValueKind.LONG -> "i64"
            ValueKind.FLOAT -> "f32"
            ValueKind.DOUBLE -> "f64"
            else -> return rowValueExpr
        }
    val rowType = rowFieldType(column)
    return if (rowType != outputType) "$rowValueExpr as $outputType" else rowValueExpr
}

/**
 * Render the initialization expression for a flattened nested-structure output field (e.g. an
 * `address: Address` reconstructed from `address_city` / `address_state` columns), validating each leaf.
 */
private fun renderNestedStructInit(
    codegenContext: ServerCodegenContext,
    columns: List<ResolvedColumn>,
    argIndex: Int,
    templateArgs: MutableList<Pair<String, Any>>,
): String {
    val structArg = "symstruct$argIndex"
    // The nested struct type comes from the base symbol provider (the real model structure).
    val firstColumn = columns.first()
    val structShape =
        codegenContext.model.expectShape(firstColumn.leafMember.container, StructureShape::class.java)
    templateArgs += structArg to codegenContext.symbolProvider.toSymbol(structShape)

    val leafLines =
        columns.mapIndexed { i, rc ->
            val leafName = codegenContext.symbolProvider.toMemberName(rc.leafMember)
            val leafInit = renderLeafInit(codegenContext, rc, "row", argIndex * 100 + i, templateArgs)
            "                $leafName: $leafInit,"
        }
    return "${typeRef(structArg)} {\n${leafLines.joinToString("\n")}\n            }"
}