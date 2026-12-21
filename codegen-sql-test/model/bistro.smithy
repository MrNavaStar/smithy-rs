$version: "2.0"

namespace com.example.bistro

use smithy.sql#column
use smithy.sql#crud
use smithy.sql#indexes
use smithy.sql#references
use smithy.sql#serverDefault
use smithy.sql#table

/// A canonical UUID identifier.
///
/// The pattern makes the planner detect this shape as a UUID column.
@pattern("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
string Id

/// A customer membership tier. Maps to a text column with a CHECK constraint.
enum MembershipTier {
    BRONZE = "bronze"
    SILVER = "silver"
    GOLD = "gold"
}

/// An order status. The literal server default `pending` is validated
/// against these values at build time.
enum OrderStatus {
    PENDING = "pending"
    CONFIRMED = "confirmed"
    CANCELLED = "cancelled"
}

/// A table number. Integer enums map to integer columns with a CHECK
/// constraint over the wire values.
intEnum TableNumber {
    ONE = 1
    TWO = 2
    THREE = 3
}

/// Money is modeled as integer minor units plus an ISO 4217 currency code.
///
/// The `Money` name is a convention the planner recognizes: `amount` must be
/// an integer or long (floats are rejected) and becomes `bigint`, and
/// `currency` becomes `char(3)` unless overridden with `@column.sqlType`.
structure Money {
    @required
    amount: Long

    @required
    currency: String
}

/// A nested structure that is flattened into prefixed columns.
structure Address {
    @required
    @length(min: 2, max: 64)
    city: String

    @required
    @length(min: 2, max: 2)
    @pattern("^[A-Z]{2}$")
    state: String
}

/// A restaurant.
@table(name: "restaurants")
@indexes(
    entries: [
        {
            columns: ["name"]
            unique: true
        }
        {
            name: "restaurants_opening_idx"
            columns: ["openedAt"]
        }
    ]
)
structure Restaurant {
    @required
    @serverDefault({ value: "uuid4" })
    id: Id

    @required
    @length(min: 1, max: 128)
    name: String

    @required
    address: Address

    @required
    @column(sqlType: "smallint")
    maxCapacity: Integer

    openedAt: Timestamp

    amenities: Document

    @serverDefault({ value: "now" })
    createdAt: Timestamp
}

/// A customer.
@table(name: "customers")
@indexes(
    entries: [
        {
            columns: ["emailAddress"]
            unique: true
        }
    ]
)
structure Customer {
    @required
    @serverDefault({ value: "uuid4" })
    id: Id

    @required
    @length(min: 1, max: 128)
    fullName: String

    @column(name: "email")
    @length(min: 3, max: 254)
    emailAddress: String

    @required
    @references(table: "restaurants")
    homeRestaurant: Id

    membershipTier: MembershipTier

    @references(table: "restaurants", onDelete: "setNull")
    favoriteRestaurant: Id

    @serverDefault({ value: "now" })
    createdAt: Timestamp
}

/// A menu, owned by a restaurant.
@table(name: "menus")
@indexes(
    entries: [
        {
            columns: ["restaurant", "name"]
            unique: true
        }
    ]
)
structure Menu {
    @required
    @serverDefault({ value: "uuid4" })
    id: Id

    @required
    @references(table: "restaurants")
    restaurant: Id

    @required
    @length(min: 1, max: 64)
    name: String

    @required
    itemCount: Integer
}

/// A menu item offered by a menu.
@table(name: "menu_items")
structure MenuItem {
    @required
    @serverDefault({ value: "uuid4" })
    id: Id

    @required
    @references(table: "menus")
    menu: Id

    @required
    availableFrom: Timestamp

    @required
    availableUntil: Timestamp
}

/// An order, keyed by the pair (customer, menu item).
@table(
    name: "orders"
    primaryKeys: ["customer", "menuItem"]
)
structure Order {
    @required
    @references(table: "customers")
    customer: Id

    @required
    @references(table: "menu_items")
    menuItem: Id

    @required
    placedAt: Timestamp

    price: Money

    @serverDefault({ value: "pending" })
    status: OrderStatus

    tableNumber: TableNumber

    @serverDefault({ value: "true" })
    isRefundable: Boolean
}

/// Input for the create-customer CRUD operation.
structure CreateCustomerInput {
    @required
    fullName: String

    @required
    homeRestaurant: Id

    emailAddress: String

    membershipTier: MembershipTier

    favoriteRestaurant: Id
}

/// Input for the get-customer CRUD operation.
structure GetCustomerInput {
    @required
    id: Id
}

/// Input for the update-customer CRUD operation. Every non-primary-key member
/// is optional, so the operation patches only the members that are present.
structure UpdateCustomerInput {
    @required
    id: Id

    fullName: String

    emailAddress: String

    membershipTier: MembershipTier

    favoriteRestaurant: Id
}

/// Input for the upsert-restaurant CRUD operation.
structure UpsertRestaurantInput {
    id: Id

    @required
    name: String

    @required
    address: Address

    @required
    maxCapacity: Integer

    openedAt: Timestamp
}

@crud(name: "customers", mode: "create")
operation CreateCustomer {
    input: CreateCustomerInput
    output: Customer
}

@crud(name: "customers", mode: "get")
operation GetCustomer {
    input: GetCustomerInput
    output: Customer
}

@crud(name: "customers", mode: "update")
operation UpdateCustomer {
    input: UpdateCustomerInput
    output: Customer
}

@crud(name: "restaurants", mode: "upsert")
operation UpsertRestaurant {
    input: UpsertRestaurantInput
    output: Restaurant
}
