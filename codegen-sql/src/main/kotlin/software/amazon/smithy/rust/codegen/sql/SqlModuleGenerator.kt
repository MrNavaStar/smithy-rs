/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.rust.codegen.sql

import software.amazon.smithy.model.shapes.OperationShape
import software.amazon.smithy.model.shapes.StructureShape
import software.amazon.smithy.rust.codegen.core.rustlang.Attribute
import software.amazon.smithy.rust.codegen.core.rustlang.CargoDependency
import software.amazon.smithy.rust.codegen.core.rustlang.CratesIo
import software.amazon.smithy.rust.codegen.core.rustlang.Feature
import software.amazon.smithy.rust.codegen.core.rustlang.RustModule
import software.amazon.smithy.rust.codegen.core.rustlang.RustWriter
import software.amazon.smithy.rust.codegen.core.smithy.RustCrate
import software.amazon.smithy.rust.codegen.server.smithy.ServerCodegenContext
import software.amazon.smithy.sql.SqlSchema
import software.amazon.smithy.sql.ddl.SqlDdlEmitter

/** The Cargo feature gating everything the SQL decorator generates. */
val SqlFeature = Feature("sql", false, listOf("dep:sqlx", "dep:uuid", "dep:chrono", "dep:serde_json"))

/** The feature-gated `sql` module: row structs, CRUD functions, conversions, handlers, macro. */
val SqlModule =
    RustModule.public(
        "sql",
        documentationOverride =
            "SQL-backed CRUD support for tabled shapes: `sqlx::FromRow` row structs, generated " +
                "CRUD functions, row-to-model conversions with validation, `@crud` operation handlers, and " +
                "the `register_crud_handlers!` macro. Everything here requires the `sql` Cargo feature.",
        additionalAttributes = listOf(Attribute.featureGate(SqlFeature.name)),
    )

// The generated code references these crates by literal path (e.g. `::sqlx::PgPool`), so symbol
// tracking never sees them; they are force-registered on the module writer instead so Cargo.toml
// lists them as optional dependencies activated by the `sql` feature. The sqlx feature set is
// dialect-specific (the driver feature in particular), so it is built from the selected dialect.
private fun SqlDeps(dialect: SqlRuntimeDialect): CargoDependency =
    CargoDependency(
        "sqlx",
        CratesIo("0.8"),
        optional = true,
        features = dialect.sqlxFeatures,
        defaultFeatures = false,
    )
private val UuidDeps = CargoDependency("uuid", CratesIo("1"), optional = true, features = setOf("v4"))
private val ChronoDeps = CargoDependency("chrono", CratesIo("0.4"), optional = true)
private val SerdeJsonDeps = CargoDependency("serde_json", CratesIo("1"), optional = true)

/**
 * Renders the `sql` module of the generated server crate, plus the committed `schema.sql` DDL.
 *
 * The module is gated behind the `sql` Cargo feature: without the feature the crate compiles
 * exactly as if this decorator did not exist. The DDL is written as a committed artifact for
 * review and drift-checking — codegen never applies it to a database.
 */
class SqlModuleGenerator(
    private val codegenContext: ServerCodegenContext,
    private val schema: SqlSchema,
    private val dialect: SqlRuntimeDialect,
) {
    fun generate(rustCrate: RustCrate) {
        if (schema.tables.isEmpty()) {
            return
        }

        rustCrate.mergeFeature(SqlFeature)
        rustCrate.withModule(SqlModule) {
            addDependency(SqlDeps(dialect))
            addDependency(UuidDeps)
            addDependency(ChronoDeps)
            addDependency(SerdeJsonDeps)

            renderSqlHelpers(this, schema.crudOperations.isNotEmpty())
            renderRowStructs(this, schema)
            renderCrudFunctions(this, codegenContext, schema, dialect)
            renderConversions(this, codegenContext, schema)
            renderHandlers(this, codegenContext, schema, dialect)
            renderRegistrationMacro(this, codegenContext, schema, dialect)
        }

        rustCrate.withFile("schema.sql") {
            writeInline(SqlDdlEmitter.emit(schema, dialect.ddlDialect))
        }
    }

    /** One `<op>_output_from_row` conversion per CRUD operation, validating every column. */
    private fun renderConversions(
        writer: RustWriter,
        codegenContext: ServerCodegenContext,
        schema: SqlSchema,
    ) {
        val tablesByName = schema.tables.associateBy { it.name }
        for (crudOp in schema.crudOperations) {
            val table =
                tablesByName[crudOp.tableName]
                    ?: failLoudly("CRUD operation `${crudOp.operationId}` targets unknown table `${crudOp.tableName}`")
            val operation = codegenContext.model.expectShape(crudOp.operationId, OperationShape::class.java)
            val outputStruct =
                codegenContext.model.expectShape(operation.output.get(), StructureShape::class.java)
            renderOutputConversion(
                writer,
                codegenContext,
                crudOp.operationId.name,
                outputStruct,
                table,
                rowStructName(table),
            )
        }
    }
}