/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

plugins {
    id("smithy-rs.kotlin-conventions")
    id("smithy-rs.publishing-conventions")
}

description = "Generates SQL persistence code (row structs, CRUD functions, and handlers) for Smithy models annotated with smithy.sql traits"
extra["displayName"] = "Smithy :: Rust :: Codegen :: SQL"
extra["moduleName"] = "software.amazon.smithy.rust.codegen.sql"

dependencies {
    implementation(project(":codegen-core"))
    implementation(project(":codegen-server"))

    // The SQL schema planner/validator from the smithy repo. These artifacts are published to
    // mavenLocal from the smithy repo until they ship in a Maven Central release, so this module
    // is only built with -PallowLocalDeps=true (see settings.gradle.kts).
    api(libs.smithy.sql)
    api(libs.smithy.sql.traits)
    implementation(libs.smithy.model)
    implementation(libs.smithy.utils)

    testImplementation(libs.junit.jupiter)
    testImplementation(libs.kotest.assertions.core.jvm)
    testRuntimeOnly(project(":rust-runtime"))
}