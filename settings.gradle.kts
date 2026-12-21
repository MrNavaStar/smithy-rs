/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

rootProject.name = "smithy-rs"

include(":codegen-core")
include(":codegen-client")
include(":codegen-client-test")
include(":codegen-server")
include(":codegen-serde")

// `codegen-sql` consumes the `smithy-sql` planner artifacts (SqlSchemaPlanner), which are not
// published to Maven Central yet and must be resolved from mavenLocal (published from the smithy
// repo). Only build these modules when local/unreleased Smithy artifacts may be resolved:
//   ./gradlew -PallowLocalDeps=true ...
// Once smithy-sql ships in a Maven Central release, this gate can be removed.
if (providers.gradleProperty("allowLocalDeps").orNull?.toBoolean() == true) {
    include(":codegen-sql")
    include(":codegen-sql-test")
}
include(":codegen-server:codegen-server-python")
include(":codegen-server:codegen-server-typescript")
include(":codegen-server-test")
// NOTE these have to be named differently or otherwise have different GAV coordinates
// due to https://github.com/gradle/gradle/issues/847
include(":codegen-server-test:codegen-server-test-python")
include(":codegen-server-test:codegen-server-test-typescript")
include(":codegen-traits")
include(":rust-runtime")
include(":aws:rust-runtime")
// NOTE: we rename the aws/rust-runtime project so that it ends up with different GAV
// coordinates otherwise it will conflict with the generic runtime which has coordinates
// `software.amazon.smithy.rust:rust-runtime`.
project(":aws:rust-runtime").name = "aws-rust-runtime"
include(":aws:sdk")
include(":aws:sdk-adhoc-test")
include(":aws:codegen-aws-sdk")
include(":fuzzgen")
