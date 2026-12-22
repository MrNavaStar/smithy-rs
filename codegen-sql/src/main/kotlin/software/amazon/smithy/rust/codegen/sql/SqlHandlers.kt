/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.rust.codegen.sql

import software.amazon.smithy.model.shapes.OperationShape
import software.amazon.smithy.model.shapes.StructureShape
import software.amazon.smithy.rust.codegen.core.rustlang.RustWriter
import software.amazon.smithy.rust.codegen.core.rustlang.rustTemplate
import software.amazon.smithy.rust.codegen.server.smithy.ServerCodegenContext
import software.amazon.smithy.sql.SqlSchema
import software.amazon.smithy.sql.traits.CrudMode

/**
 * Render one handler struct per CRUD operation. Each handler is a named `Clone` struct holding the
 * connection pool, with a manual `Handler` impl whose `Future` is a concrete
 * `Pin<Box<dyn Future + Send>>` type. The concrete future type matters: the service builder
 * requires `<Handler as Service>::Future: Send` (the tower plugin chain needs to move handler
 * futures across threads), which cannot be proven through an opaque `impl Handler` return type but
 * is trivially true for a boxed `Send` future.
 *
 * Each handler runs the generated CRUD function against the table, converts the row to the
 * operation's output struct, and maps every failure through `internal_server_error`. The `get`
 * mode additionally turns a missing row into `CrudError::RowNotFound`.
 *
 * The pool type in each handler struct is the one [dialect] selects (`PgPool`, `SqlitePool`, or
 * `MySqlPool` — MariaDB rides sqlx's MySQL driver).
 */
fun renderHandlers(
    writer: RustWriter,
    codegenContext: ServerCodegenContext,
    schema: SqlSchema,
    dialect: SqlRuntimeDialect,
) {
    val tablesByName = schema.tables.associateBy { it.name }
    for (crudOp in schema.crudOperations) {
        val table =
            tablesByName[crudOp.tableName]
                ?: failLoudly("CRUD operation `${crudOp.operationId}` targets unknown table `${crudOp.tableName}`")
        val operation = codegenContext.model.expectShape(crudOp.operationId, OperationShape::class.java)
        val opName = crudOp.operationId.name
        val snakeOp = sqlSnakeCase(opName)
        val inputStruct =
            codegenContext.model.expectShape(operation.input.get(), StructureShape::class.java)
        val outputStruct =
            codegenContext.model.expectShape(operation.output.get(), StructureShape::class.java)
        val inputSymbol = codegenContext.symbolProvider.toSymbol(inputStruct)
        val outputSymbol = codegenContext.symbolProvider.toSymbol(outputStruct)
        val errorSymbol = codegenContext.symbolProvider.symbolForOperationError(operation)
        val structName = "${opName}Handler"
        val fnName = "${snakeOp}_handler"
        val conversionFn = "${snakeOp}_output_from_row"
        val tableName = sqlSnakeCase(table.name)

        val rowExpr =
            when (crudOp.mode) {
                CrudMode.GET -> {
                    val inputColumns = resolveInputColumns(codegenContext, table, inputStruct)
                    val pkArgs =
                        pkColumns(table).joinToString(", ") { column ->
                            val rc =
                                inputColumns[column.name]
                                    ?: failLoudly(
                                        "get handler for `${crudOp.operationId}` has no input member for primary " +
                                            "key column `${column.name}`",
                                    )
                            bindExpr(
                                rc,
                                fieldHasAsString(rc.leafMember, codegenContext.model),
                                ".map_err(internal_server_error)",
                            )
                        }
                    "get_$tableName(&pool, $pkArgs)\n                .await\n                .map_err(internal_server_error)?\n" +
                        "                .ok_or(CrudError::RowNotFound)\n                .map_err(internal_server_error)?"
                }
                CrudMode.CREATE -> "insert_$tableName(&pool, &input)\n                .await\n                .map_err(internal_server_error)?"
                CrudMode.UPDATE -> "update_$tableName(&pool, &input)\n                .await\n                .map_err(internal_server_error)?"
                CrudMode.UPSERT -> "upsert_$tableName(&pool, &input)\n                .await\n                .map_err(internal_server_error)?"
            }

        writer.rustTemplate(
            """
            /// `$opName` handler: performs the operation through the `${table.name}` table.
            ##[derive(::std::clone::Clone)]
            pub struct $structName {
                pool: ${dialect.poolType},
            }

            impl $structName {
                /// Construct the handler from a ${dialect.poolDocName} connection pool.
                pub fn new(pool: ${dialect.poolType}) -> Self {
                    Self { pool }
                }
            }

            /// Construct the [`$structName`] from a ${dialect.poolDocName} connection pool.
            pub fn $fnName(pool: ${dialect.poolType}) -> $structName {
                $structName::new(pool)
            }

            impl ::aws_smithy_legacy_http_server::operation::Handler<crate::operation_shape::$opName, ()> for $structName {
                type Future =
                    ::std::pin::Pin<::std::boxed::Box<dyn ::std::future::Future<Output = ::std::result::Result<#{output}, #{error}>> + Send>>;

                fn call(&mut self, input: #{input}, _exts: ()) -> Self::Future {
                    let pool = self.pool.clone();
                    ::std::boxed::Box::pin(async move {
                        let row = $rowExpr;
                        let output = $conversionFn(row)
                            .map_err(internal_server_error)?;
                        Ok(output)
                    })
                }
            }
            """,
            "input" to inputSymbol,
            "output" to outputSymbol,
            "error" to errorSymbol,
        )
    }
}

/**
 * Render the `register_crud_handlers!` macro, which chains the generated handler factories onto
 * a service builder:
 *
 * ```ignore
 * let builder = BistroService::builder(BistroServiceConfig::builder().build());
 * let app = $crate::register_crud_handlers!(builder, pool).build_unchecked();
 * ```
 *
 * The macro lives inside the feature-gated `sql` module, so it only exists when the `sql` Cargo
 * feature is enabled. `#[macro_export]` re-exports it at the crate root. The pool it takes is the
 * one [dialect] selects.
 */
fun renderRegistrationMacro(
    writer: RustWriter,
    codegenContext: ServerCodegenContext,
    schema: SqlSchema,
    dialect: SqlRuntimeDialect,
) {
    val calls =
        schema.crudOperations.joinToString("\n            .") { crudOp ->
            val snakeOp = sqlSnakeCase(crudOp.operationId.name)
            "${snakeOp}(\$crate::sql::${snakeOp}_handler(\$pool.clone()))"
        }
    writer.rustTemplate(
        """
        /// Register the generated CRUD handlers on a service builder.
        ///
        /// Takes the builder and a `${dialect.poolType}`; each CRUD operation gets its generated
        /// handler. Returns the builder so registrations can be chained.
        ##[macro_export]
        macro_rules! register_crud_handlers {
            (${'$'}builder:expr, ${'$'}pool:expr) => {
                ${'$'}builder.$calls
            };
        }
        """,
    )
}