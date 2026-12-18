# OpsPilot Payments

[![Build and test](https://github.com/yatri04/OpsPilot-Payments/actions/workflows/build.yml/badge.svg)](https://github.com/yatri04/OpsPilot-Payments/actions/workflows/build.yml)

A Java 21, Spring Boot and PostgreSQL simulator for one full INR payment per order. Explore failures, retries and refunds without real money or a payment gateway.

## Start with Docker Compose

Install Docker with Compose and run these commands from PowerShell. Keep the generated password private.

```powershell
$env:APP_PASSWORD = [guid]::NewGuid().ToString("N")
$env:APP_PASSWORD | Set-Clipboard
docker compose up --build -d
docker compose logs -f app
```

After startup, press Ctrl+C to leave the logs. Open [the dashboard](http://localhost:8080), sign in as **operator** and paste the generated password. The variable lasts for the current terminal session. You can also set APP_PASSWORD in an ignored .env file for Compose. Use at least 12 characters and at most 72 UTF-8 bytes.

## Try a payment

1. Create a ₹499 order. Simulate a failure and check the net stays at ₹0.
2. Send success with a new event ID. The order becomes paid and the net reaches ₹499.
3. Replay the same event. DUPLICATE leaves the amount unchanged. A new success ID returns ALREADY_PAID.
4. Search by order or event ID, reopen the order and confirm a full refund. The original credit remains visible and the net returns to ₹0.
5. Filter by status. The summary covers all orders, while the table shows ten matching orders per page. Failed orders count only those still awaiting a successful retry.

## API and consistency

After login, explore [Swagger UI](http://localhost:8080/swagger-ui/index.html) or [OpenAPI JSON](http://localhost:8080/v3/api-docs). Use integer paise, for example 49900 for ₹499. The dashboard and API require authentication. For a non-browser client, use HTTP Basic on localhost or HTTPS, retain the XSRF-TOKEN cookie from GET /api/summary and send its value in the X-XSRF-TOKEN header with the cookie on writes.

| Method | Route | Purpose |
| --- | --- | --- |
| POST | /api/orders | Create a new order with amountPaise |
| GET | /api/orders | Filter by q, status and zero-based page |
| GET | /api/orders/{id} | Read gross, refunded and net amounts |
| GET | /api/orders/{id}/history | List unique events and refunds |
| GET | /api/summary | Read dashboard totals |
| POST | /api/events/payment-succeeded | Record eventId, orderId and amountPaise |
| POST | /api/events/payment-failed | Record the same fields for a failed attempt |
| POST | /api/orders/{id}/refund | Refund the entire credit once |

Creating an order always allocates a new UUID. For event retries, reuse the same event ID, order, kind and amount. PostgreSQL row locks serialize attempts on one order. Unique keys enforce one event per ID, one credit per order and one refund per credit. A repeated refund returns DUPLICATE. A refunded order cannot be credited again. Rejected attempts roll back, and identical retries create no extra history rows.

## Development and tests

Run `docker compose run --rm tests` in the same shell. Use `docker compose down` to stop services and preserve the volume. Tests insert simulated orders in the configured database, so use a dedicated demo database. GitHub Actions uses a fresh PostgreSQL 16 service for each run.

Alternatively use JDK 21 and Maven 3.9. Set APP_PASSWORD as above, run `docker compose up -d db`, then `mvn verify` and `mvn spring-boot:run`. The default JDBC URL is jdbc:postgresql://localhost:55432/postgres. Override DB_URL, DB_USER and DB_PASSWORD for another local PostgreSQL database. Startup applies the additive schema in src/main/resources/schema.sql.

## Render demo

[Deploy the Blueprint](https://dashboard.render.com/blueprint/new?repo=https://github.com/yatri04/OpsPilot-Payments) from main. Review both free plans before applying. The [Blueprint](render.yaml) creates a Docker service and a separate PostgreSQL database with external database access disabled. Sign in as operator using the generated APP_PASSWORD from the web service's Environment settings. Keep this value private. The local password and database are separate.

[Free Render databases expire after 30 days](https://render.com/docs/free). Use simulated data only. This single-operator demo has no gateway verification, user registration, partial refunds or real payment processing.