# OpsPilot Payments

A Java 21 and Spring Boot simulator for one full INR payment per order. Try sending the same success notification twice and inspect the ledger. No API keys or real money are involved.

## Run on Windows

Start Docker Desktop with Linux containers. Extract the ZIP, open the folder containing compose.yaml in PowerShell and run

```powershell
docker compose up --build -d
docker compose logs -f app
```

Wait for "Started PaymentsApplication". Press Ctrl+C to leave the log view. Open [localhost:8080](http://localhost:8080). The initial build downloads Maven dependencies and container images.

| Click | Expected result | Credited |
|---|---|---|
| Create ₹499 order | PENDING | ₹0 |
| Send success | APPLIED | ₹499 |
| Replay same event | DUPLICATE | ₹499 |
| Try new event ID | ALREADY_PAID | ₹499 |

Replay resends the most recent successful delivery, including one sent with a new event ID. Creating an order resets the visible history. The database retains orders and unique events after a refresh. Copy the order UUID and visit /api/orders/{id} to inspect a previous order.

Run the nine JUnit integration tests and then stop the services with

```powershell
docker compose run --rm tests
docker compose down
```

The volume preserves data. Tests create new orders with random IDs in the demo database. Use a dedicated local database only. The app has no authentication or webhook signature verification. Keep it local.

## Run directly in an IDE

Use a full JDK 21 and Maven 3.9. Start only PostgreSQL with `docker compose up -d db`. Import pom.xml as a Maven project. Run `mvn test` and then `mvn spring-boot:run`. An existing empty PostgreSQL database also works with DB_URL (JDBC URL), DB_USER and DB_PASSWORD set in your environment. The schema is created at startup.

## How it works

1. PaymentController validates JSON. Send POST /api/orders with `{"amountPaise":49900}`. Integer paise avoid rounding errors.
2. POST /api/events/payment-succeeded accepts `{"eventId":"evt_demo","orderId":"<UUID returned by step 1>","amountPaise":49900}`. The endpoint represents a successful payment. GET /api/orders/{id} reads the resulting total.
3. Ledger.credit checks the order and amount. Within one transaction it inserts the event and attempts to insert a credit. PostgreSQL enforces a primary key on each event ID and another on credits.order_id. A conflict on the first means a retry or a reused ID. A conflict on the second means the order is already paid. A rollback removes both writes if processing fails.
4. Ledger.get sums only credited events. A new event for an already paid order remains in payment_events for inspection. Replaying an existing event adds no row. The HTTP response can change on retry while the payment total stays the same. This is idempotency.

Invalid input returns 400, unknown orders return 404, and amount mismatches or event IDs reused across orders return 409. Creating an order always creates a new ID. Only payment processing is idempotent.

## Continuous integration

GitHub Actions runs `mvn verify` on pushes and pull requests using Java 21 and a fresh PostgreSQL 16 service. The nine integration tests exercise the HTTP API and database together.

## Interview walkthrough

Open src/main/resources/schema.sql, then src/main/java/dev/opspilot/Ledger.java and finally src/test/java/dev/opspilot/PaymentsTest.java. Look for retryDoesNotDoubleCount and the two concurrent tests. The latter release two HTTP clients together. A separate read followed by an unconstrained write could let both clients see an unpaid order. The unique constraint lets PostgreSQL decide which write wins.

The blankEventIdLeavesOrderPending test checks that a blank event ID returns HTTP 400 and leaves the order pending with no recorded events.

## Scope

Simulated success events only. Partial payments, refunds, failures, ordering rules, real Stripe integration and reconciliation are outside this milestone.
