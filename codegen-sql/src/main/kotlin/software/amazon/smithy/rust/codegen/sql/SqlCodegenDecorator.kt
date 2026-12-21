/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.rust.codegen.sql

import software.amazon.smithy.codegen.core.CodegenException
import software.amazon.smithy.model.Model
import software.amazon.smithy.model.shapes.ServiceShape
import software.amazon.smithy.model.shapes.Shape
import software.amazon.smithy.model.shapes.ShapeId
import software.amazon.smithy.model.traits.Trait
import software.amazon.smithy.rust.codegen.core.smithy.RustCrate
import software.amazon.smithy.rust.codegen.core.smithy.traits.SyntheticInputTrait
import software.amazon.smithy.rust.codegen.core.smithy.traits.SyntheticOutputTrait
import software.amazon.smithy.rust.codegen.core.smithy.transformers.allErrors
import software.amazon.smithy.rust.codegen.core.util.orNull
import software.amazon.smithy.rust.codegen.server.smithy.ServerCodegenContext
import software.amazon.smithy.rust.codegen.server.smithy.ServerRustSettings
import software.amazon.smithy.rust.codegen.server.smithy.customize.ServerCodegenDecorator
import software.amazon.smithy.rust.codegen.server.smithy.customizations.addErrorShapeToModelOperations
import software.amazon.smithy.sql.SqlSchema
import software.amazon.smithy.sql.SqlSchemaException
import software.amazon.smithy.sql.SqlSchemaPlanner

/**
 * Generates the `sql` module of the generated server crate for models annotated with
 * `smithy.sql` traits: row structs, CRUD functions, row-to-model conversions, `@crud`
 * handler implementations, and a handler registration macro.
 *
 * The decorator consumes the validated schema plan produced by [SqlSchemaPlanner] (the same
 * planner that backs the `sqlSchema` smithy-build plugin in the smithy repo) and re-asserts
 * against the Smithy model whatever it needs (member shapes, symbols, error types).
 *
 * Everything SQL-related is gated behind the generated crate's `sql` Cargo feature, so a crate
 * that does not enable the feature compiles without pulling in sqlx and friends.
 */
class SqlCodegenDecorator : ServerCodegenDecorator {
    override val name: String = "SqlCodegen"
    override val order: Byte = 0

    private var schema: SqlSchema? = null

    override fun transformModel(
        service: ServiceShape,
        model: Model,
        settings: ServerRustSettings,
    ): Model {
        val plan = plan(plannerModel(model))
        this.schema = plan
        if (plan.crudOperations.isEmpty()) {
            return model
        }
        // CRUD handlers talk to a database, which can fail for reasons the model does not
        // capture (connectivity, constraint violations, a missing row, ...). Give every CRUD
        // operation an internal-server-error variant so the generated handlers have somewhere to
        // put those failures. Note this is deliberately NOT gated on the operation having no
        // errors: constrained CRUD inputs already carry `smithy.framework#ValidationException`
        // (attached by AttachValidationExceptionToConstrainedOperationInputs during baseline
        // transforms), but that variant cannot represent infrastructure failures. The injection is
        // scoped to CRUD operations only, so non-CRUD operations are untouched.
        val crudOperationIds = plan.crudOperations.map { it.operationId }.toSet()
        return addErrorShapeToModelOperations(service, model) { operation ->
            operation.id in crudOperationIds &&
                operation.allErrors(model).none { it.id.name == "InternalServerError" }
        }
    }

    override fun extras(
        codegenContext: ServerCodegenContext,
        rustCrate: RustCrate,
    ) {
        val plan = this.schema ?: plan(plannerModel(codegenContext.model))
        val dialect = SqlRuntimeDialect.fromSettings(codegenContext.settings)
        SqlModuleGenerator(codegenContext, plan, dialect).generate(rustCrate)
    }

    private fun plan(model: Model): SqlSchema =
        try {
            SqlSchemaPlanner.plan(model)
        } catch (e: SqlSchemaException) {
            throw CodegenException("failed to plan the SQL schema", e)
        }
}

/**
 * Reconstructs the user-facing model so that [SqlSchemaPlanner] sees exactly what the author
 * wrote, before `OperationNormalizer` ran.
 *
 * The normalizer replaces every operation's input and output with synthetic copies (in the
 * `<namespace>.synthetic` namespace) that inherit all traits of the original shape. Since the
 * planner scans the whole model for `@table.sql` shapes, those inherited traits would make
 * every table appear twice. This undoes the normalization: operations are re-pointed at their
 * original input/output shapes (the normalizer leaves the originals in the model), operations
 * that originally had no input/output get the unit shape back, and the synthetic copies are
 * dropped. The model returned by [SqlCodegenDecorator.transformModel] is left untouched —
 * downstream codegen needs the synthetic shapes.
 */
private fun plannerModel(model: Model): Model {
    val builder = model.toBuilder()
    val unitId = ShapeId.from("smithy.api#Unit")

    // 1. Re-point every operation's input/output away from the synthetic copies back to the
    //    originals the author wrote. OperationNormalizer leaves the originals in the model, so
    //    they are resolvable here. An operation that originally had no input/output (whose
    //    synthetic copy therefore has a null `originalId`) gets the unit shape back, which is
    //    what the planner treats as "no input/output".
    for (operation in model.getOperationShapes()) {
        var rebuilt = operation.toBuilder()
        var changed = false

        val inputTrait = traitOf(model, operation.input.orNull(), SyntheticInputTrait::class.java)
        if (inputTrait != null) {
            val original = inputTrait.originalId?.takeIf { model.getShape(it).isPresent } ?: unitId
            rebuilt = rebuilt.input(original)
            changed = true
        }

        val outputTrait = traitOf(model, operation.output.orNull(), SyntheticOutputTrait::class.java)
        if (outputTrait != null) {
            val original = outputTrait.originalId?.takeIf { model.getShape(it).isPresent } ?: unitId
            rebuilt = rebuilt.output(original)
            changed = true
        }

        if (changed) {
            builder.removeShape(operation.id)
            builder.addShape(rebuilt.build())
        }
    }

    // 2. Drop the synthetic copies (and their member shapes) so the traits they inherited from
    //    the originals — notably `@table.sql` — don't make the planner see every table twice.
    for (shape in model.toSet()) {
        if (isSynthetic(shape)) {
            shape.asStructureShape().orElse(null)?.getAllMembers()?.values
                ?.forEach { builder.removeShape(it.id) }
            builder.removeShape(shape.id)
        }
    }
    return builder.build()
}

private fun <T : Trait> traitOf(
    model: Model,
    shapeId: ShapeId?,
    traitClass: Class<T>,
): T? =
    if (shapeId == null) {
        null
    } else {
        model.getShape(shapeId).flatMap { it.getTrait(traitClass) }.orElse(null)
    }

private fun isSynthetic(shape: Shape): Boolean =
    shape.getTrait(SyntheticInputTrait::class.java).isPresent ||
        shape.getTrait(SyntheticOutputTrait::class.java).isPresent