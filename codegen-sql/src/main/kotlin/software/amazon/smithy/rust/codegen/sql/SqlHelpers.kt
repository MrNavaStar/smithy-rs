/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.rust.codegen.sql

import software.amazon.smithy.rust.codegen.core.rustlang.RustWriter
import software.amazon.smithy.rust.codegen.core.rustlang.rustTemplate

/**
 * Render the `CrudError` enum shared by every generated CRUD function, plus the runtime helpers the
 * generated code leans on (UUID parsing, timestamp conversion, Document <-> serde_json conversion, and
 * the CrudError -> InternalServerError mapping used by handlers).
 *
 * [includeInternalServerError] is false when the model has no CRUD operations, in which case no
 * `InternalServerError` error shape exists to reference.
 */
fun renderSqlHelpers(writer: RustWriter, includeInternalServerError: Boolean) {
    renderCrudError(writer)
    renderHelperFunctions(writer, includeInternalServerError)
}

private fun renderCrudError(writer: RustWriter) {
    writer.rustTemplate(
        """
        /// An error raised while talking to the database or converting between SQL rows and model types.
        ##[derive(Debug)]
        pub enum CrudError {
            /// The database returned an error.
            Sql(::sqlx::Error),
            /// A UUID string could not be parsed.
            UuidParse(::uuid::Error),
            /// A value violated a modeled constraint (regex, length, enum, range, ...).
            Constraint(::std::string::String),
            /// The expected row does not exist.
            RowNotFound,
        }

        impl ::std::fmt::Display for CrudError {
            fn fmt(&self, f: &mut ::std::fmt::Formatter<'_>) -> ::std::fmt::Result {
                match self {
                    CrudError::Sql(e) => write!(f, "database error: {e}"),
                    CrudError::UuidParse(e) => write!(f, "invalid UUID: {e}"),
                    CrudError::Constraint(msg) => write!(f, "constraint violation: {msg}"),
                    CrudError::RowNotFound => write!(f, "row not found"),
                }
            }
        }

        impl ::std::error::Error for CrudError {}
        """,
    )
}

private fun renderHelperFunctions(
    writer: RustWriter,
    includeInternalServerError: Boolean,
) {
    writer.rustTemplate(
        """
        /// Parse a UUID string, mapping parse failures to [CrudError::UuidParse].
        pub fn parse_uuid(value: &str) -> ::std::result::Result<::uuid::Uuid, CrudError> {
            ::uuid::Uuid::parse_str(value).map_err(CrudError::UuidParse)
        }

        /// Convert a Smithy timestamp to a `chrono` UTC DateTime, failing when out of range.
        pub fn smithy_to_chrono(
            timestamp: &::aws_smithy_types::DateTime,
        ) -> ::std::result::Result<::chrono::DateTime<::chrono::Utc>, CrudError> {
            ::chrono::DateTime::from_timestamp(timestamp.secs(), timestamp.subsec_nanos())
                .ok_or_else(|| CrudError::Constraint(format!("timestamp out of range: {}", timestamp.secs())))
        }

        /// Recursively convert a `serde_json::Value` into an `aws_smithy_types::Document`.
        pub fn document_from_value(value: &::serde_json::Value) -> ::aws_smithy_types::Document {
            use ::aws_smithy_types::{Document, Number};
            match value {
                ::serde_json::Value::Null => Document::Null,
                ::serde_json::Value::Bool(b) => Document::Bool(*b),
                ::serde_json::Value::Number(n) => {
                    if let Some(u) = n.as_u64() {
                        Document::Number(Number::PosInt(u))
                    } else if let Some(i) = n.as_i64() {
                        Document::Number(Number::NegInt(i))
                    } else {
                        Document::Number(Number::Float(n.as_f64().unwrap_or(0.0)))
                    }
                }
                ::serde_json::Value::String(s) => Document::String(s.clone()),
                ::serde_json::Value::Array(arr) => Document::Array(arr.iter().map(document_from_value).collect()),
                ::serde_json::Value::Object(obj) => {
                    Document::Object(obj.iter().map(|(k, v)| (k.clone(), document_from_value(v))).collect())
                }
            }
        }

        /// Recursively convert an `aws_smithy_types::Document` into a `serde_json::Value`.
        pub fn document_to_value(document: &::aws_smithy_types::Document) -> ::serde_json::Value {
            use ::aws_smithy_types::{Document, Number};
            match document {
                Document::Object(obj) => ::serde_json::Value::Object(
                    obj.iter().map(|(k, v)| (k.clone(), document_to_value(v))).collect(),
                ),
                Document::Array(arr) => ::serde_json::Value::Array(arr.iter().map(document_to_value).collect()),
                Document::Number(n) => match n {
                    Number::PosInt(u) => ::serde_json::Value::from(*u),
                    Number::NegInt(i) => ::serde_json::Value::from(*i),
                    Number::Float(f) => ::serde_json::Value::from(*f),
                },
                Document::String(s) => ::serde_json::Value::String(s.clone()),
                Document::Bool(b) => ::serde_json::Value::Bool(*b),
                Document::Null => ::serde_json::Value::Null,
            }
        }
        """,
    )

    if (includeInternalServerError) {
        writer.rustTemplate(
            """
            /// Map a [CrudError] to the generated `InternalServerError` error variant.
            pub fn internal_server_error(error: CrudError) -> crate::error::InternalServerError {
                crate::error::InternalServerError {
                    message: error.to_string(),
                }
            }
            """,
        )
    }
}