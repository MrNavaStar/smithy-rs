/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

description = "Generates Rust code from the bistro SQL model and checks the generated crate compiles"
extra["displayName"] = "Smithy :: Rust :: Codegen :: SQL :: Test"
extra["moduleName"] = "software.amazon.smithy.rust.kotlin.codegen.sql.test"

tasks["jar"].enabled = false

plugins {
    java
    alias(libs.plugins.smithy.gradle.base)
    alias(libs.plugins.smithy.gradle.jar)
}

val pluginName = "rust-server-codegen"
val workingDirUnderBuildDir = "smithyprojections/codegen-sql-test/"

dependencies {
    // Puts the `rust-server-codegen` plugin and the SQL decorator (ServiceLoader-discovered)
    // on the smithy-build classpath.
    implementation(project(":codegen-server"))
    implementation(project(":codegen-sql"))
    implementation(libs.smithy.aws.traits)
    implementation(libs.smithy.sql.traits)
}

smithy {
    format.set(false)
}

val bistroCodegenTests =
    listOf(
        // Default dialect (Postgres): the hand-written macro-expansion test in `tests/` is copied
        // into this crate and constructs a `PgPool`.
        CodegenTest(
            service = "com.example.bistro#BistroService",
            module = "bistro",
            imports = listOf("model/bistro.smithy", "model/bistro_service.smithy"),
        ),
        // The same model generated for the SQLite and MariaDB runtimes. These crates have no
        // hand-written tests (the macro-expansion check is Postgres-specific); compiling them
        // verifies the per-dialect pool type, placeholders, upsert syntax, and the MariaDB
        // UPDATE select-back strategy type-check.
        CodegenTest(
            service = "com.example.bistro#BistroService",
            module = "bistro-sqlite",
            imports = listOf("model/bistro.smithy", "model/bistro_service.smithy"),
            extraConfig = """, "customizationConfig": {"sql": {"dialect": "sqlite"}}""",
        ),
        CodegenTest(
            service = "com.example.bistro#BistroService",
            module = "bistro-mariadb",
            imports = listOf("model/bistro.smithy", "model/bistro_service.smithy"),
            extraConfig = """, "customizationConfig": {"sql": {"dialect": "mariadb"}}""",
        ),
    )

project.registerGenerateSmithyBuildTask(rootProject, pluginName, bistroCodegenTests)
project.registerGenerateCargoWorkspaceTask(rootProject, pluginName, bistroCodegenTests, workingDirUnderBuildDir)
project.registerGenerateCargoConfigTomlTask(layout.buildDirectory.dir(workingDirUnderBuildDir).get().asFile)

tasks["smithyBuild"].dependsOn("generateSmithyBuild")
tasks["assemble"].finalizedBy("generateCargoWorkspace", "generateCargoConfigToml")

project.registerCargoCommandsTasks(layout.buildDirectory.dir(workingDirUnderBuildDir).get().asFile)

// Copy hand-written Rust test files (e.g. the macro expansion check) into the generated crate so
// the cargo tasks compile and run them. Must run after `smithyBuild` regenerates the crate.
val generatedCrateDir =
    layout.buildDirectory.dir("${workingDirUnderBuildDir}bistro/rust-server-codegen").get().asFile

tasks.register<Copy>("copySqlTests") {
    description = "copy hand-written Rust test files into the generated crate"
    from(project.fileTree("tests"))
    into(generatedCrateDir.resolve("tests"))
    dependsOn("smithyBuild")
}

tasks.named("cargoCheck") { dependsOn("copySqlTests") }
tasks.named("cargoTest") { dependsOn("copySqlTests") }