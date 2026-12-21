// Compile-time check that the generated `register_crud_handlers!` macro expands and type-checks
// against the real service builder. It never serves a request or touches a database: the pool is
// constructed lazily, so no connection is made.
#![cfg(feature = "sql")]

use bistro::server::body::Body;
use bistro::{BistroService, BistroServiceBuilder, BistroServiceConfig};

#[test]
fn crud_handlers_register_on_the_service_builder() {
    // `connect_lazy` needs a Tokio runtime context, but it never actually connects.
    let runtime = tokio::runtime::Runtime::new().expect("tokio runtime");
    let pool = runtime
        .block_on(async { sqlx::PgPool::connect_lazy("postgres://localhost/test") })
        .expect("lazy pool");
    // `Body` must be named explicitly: the builder's body type parameter cannot be inferred from
    // the `build_unchecked` bounds, because the generated `FromRequest` impls are generic over any
    // `HttpBody`.
    let builder: BistroServiceBuilder<Body, _, _, _> =
        BistroService::builder(BistroServiceConfig::builder().build());
    // The macro chains every generated CRUD handler onto the builder; building the service
    // exercises the full plugin chain bounds (handler must be Clone with Send futures).
    let _app = bistro::register_crud_handlers!(builder, pool).build_unchecked();
}