package dev.opspilot;

import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.*;
import static dev.opspilot.Ledger.Outcome.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"spring.security.user.password=test-only-password","ops.interval=3600000"})
class PaymentsTest {
    @Autowired TestRestTemplate anonymous;
    TestRestTemplate http;
    static final String FAIL = "/api/events/payment-failed";

    @org.junit.jupiter.api.BeforeEach
    void login() {
        http = anonymous.withBasicAuth("operator", "test-only-password");
        String cookie = http.getForEntity("/api/summary", String.class).getHeaders()
                .get("Set-Cookie").stream().filter(s -> s.startsWith("XSRF-TOKEN="))
                .findFirst().orElseThrow().split(";")[0];
        http.getRestTemplate().getInterceptors().add((request, body, next) -> {
            request.getHeaders().add("Cookie", cookie);
            request.getHeaders().add("X-XSRF-TOKEN", cookie.substring("XSRF-TOKEN=".length()));
            return next.execute(request, body);
        });
    }

    @Test void protectsOrdersAndDocumentsApi() {
        assertEquals(401, anonymous.getForEntity("/api/orders", String.class).getStatusCode().value());
        assertEquals(403, anonymous.withBasicAuth("operator", "test-only-password")
                .postForEntity("/api/orders", Map.of("amountPaise", 1), String.class).getStatusCode().value());
        assertTrue(http.getForObject("/v3/api-docs", String.class).contains("/api/orders/{id}/refund"));
    }

    @Test void failureCanRecoverAndRefundOnlyOnce() {
        UUID id = create();
        var failed = event(id);
        String refund = "/api/orders/" + id + "/refund";
        assertEquals(409, http.postForEntity(refund, null, String.class).getStatusCode().value());
        assertEquals(FAILED, http.postForObject(FAIL, failed, Ledger.Receipt.class).outcome());
        assertEquals(DUPLICATE, http.postForObject(FAIL, failed, Ledger.Receipt.class).outcome());
        assertEquals(409, http.postForEntity(EVENTS, failed, String.class).getStatusCode().value());
        var found = http.getForObject("/api/orders?status=FAILED&q=" + failed.eventId(), Ledger.Order[].class);
        assertEquals(1, found.length);
        assertEquals(id, found[0].id());
        assertEquals(APPLIED, send(event(id)));
        assertEquals(409, http.postForEntity(FAIL, event(id), String.class).getStatusCode().value());
        var receipt = http.postForObject(refund, null, Ledger.Receipt.class);
        assertEquals(REFUNDED, receipt.outcome());
        assertEquals(0, receipt.order().netPaise());
        assertEquals(49900, receipt.order().refundedPaise());
        assertEquals(DUPLICATE, http.postForObject(refund, null, Ledger.Receipt.class).outcome());
        assertEquals(3, http.getForObject("/api/orders/" + id + "/history", Ledger.Entry[].class).length);
        assertEquals(ALREADY_PAID, send(event(id)));
        assertEquals("REFUNDED", http.getForObject("/api/orders/" + id, Ledger.Order.class).status());
    }
    @Autowired JdbcTemplate db;
    static final String EVENTS = "/api/events/payment-succeeded";

    UUID create() {
        var response = http.postForEntity("/api/orders", Map.of("amountPaise", 49900), Ledger.Order.class);
        assertEquals(201, response.getStatusCode().value());
        var order = response.getBody();
        assertEquals("PENDING", order.status());
        assertEquals(0, order.paidPaise());
        return order.id();
    }

    PaymentController.Success event(UUID id) {
        return new PaymentController.Success("evt_" + UUID.randomUUID(), id, 49900);
    }

    Ledger.Outcome send(PaymentController.Success event) {
        var response = http.postForEntity(EVENTS, event, Ledger.Receipt.class);
        assertEquals(200, response.getStatusCode().value());
        return response.getBody().outcome();
    }

    void checkPaid(UUID id, int expectedEvents) {
        var order = http.getForObject("/api/orders/" + id, Ledger.Order.class);
        assertEquals("PAID", order.status());
        assertEquals(49900, order.paidPaise());
        assertEquals(1, order.creditCount());
        assertEquals(expectedEvents, db.queryForObject(
                "SELECT count(*) FROM payment_events WHERE order_id = ?", Integer.class, id));
    }

    @Test void retryDoesNotDoubleCount() {
        UUID id = create();
        var success = event(id);
        assertEquals(APPLIED, send(success));
        assertEquals(DUPLICATE, send(success));
        checkPaid(id, 1);
    }

    @Test void differentEventsForSameOrderCreditOnce() {
        UUID id = create();
        assertEquals(APPLIED, send(event(id)));
        assertEquals(ALREADY_PAID, send(event(id)));
        checkPaid(id, 2);
    }

    @Test void eventIdCannotBeReusedAcrossOrders() {
        var first = event(create());
        UUID second = create();
        assertEquals(APPLIED, send(first));
        var conflict = new PaymentController.Success(first.eventId(), second, 49900);
        assertEquals(409, http.postForEntity(EVENTS, conflict, String.class).getStatusCode().value());
        assertEquals("PENDING", http.getForObject("/api/orders/" + second, Ledger.Order.class).status());
    }

    @Test void wrongAmountDoesNotConsumeId() {
        var correct = event(create());
        var wrong = new PaymentController.Success(correct.eventId(), correct.orderId(), 500);
        assertEquals(409, http.postForEntity(EVENTS, wrong, String.class).getStatusCode().value());
        assertEquals(APPLIED, send(correct));
        checkPaid(correct.orderId(), 1);
    }

    @Test void blankEventIdLeavesOrderPending() {
        UUID id = create();
        var invalid = new PaymentController.Success("   ", id, 49900);
        assertEquals(400, http.postForEntity(EVENTS, invalid, String.class).getStatusCode().value());
        var order = http.getForObject("/api/orders/" + id, Ledger.Order.class);
        assertEquals("PENDING", order.status());
        assertEquals(0, order.paidPaise());
        assertEquals(0, db.queryForObject(
                "SELECT count(*) FROM payment_events WHERE order_id = ?", Integer.class, id));
    }

    @Test void rejectsUnknownOrder() {
        assertEquals(404, http.postForEntity(EVENTS, event(UUID.randomUUID()), String.class).getStatusCode().value());
    }

    @Test void rejectsInvalidAmounts() {
        for (Number value : List.of(0, -1, 1.5)) {
            assertEquals(400, http.postForEntity("/api/orders",
                    Map.of("amountPaise", value), String.class).getStatusCode().value());
        }
    }

    @Test void concurrentRefundsReverseOneCredit() throws Exception {
        UUID id = create();
        assertEquals(APPLIED, send(event(id)));
        var gate = new CyclicBarrier(2);
        Callable<Ledger.Outcome> refund = () -> {
            gate.await(5, TimeUnit.SECONDS);
            return http.postForObject("/api/orders/" + id + "/refund", null, Ledger.Receipt.class).outcome();
        };
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(refund);
            var second = pool.submit(refund);
            assertEquals(Set.of(REFUNDED, DUPLICATE),
                    Set.of(first.get(15, TimeUnit.SECONDS), second.get(15, TimeUnit.SECONDS)));
        }
        var order = http.getForObject("/api/orders/" + id, Ledger.Order.class);
        assertEquals(0, order.netPaise());
        assertEquals(49900, order.refundedPaise());
    }

    @Test void concurrentRetriesCreditOnce() throws Exception {
        UUID id = create();
        var success = event(id);
        var results = race(success, success);
        assertEquals(Set.of(APPLIED, DUPLICATE), results);
        checkPaid(id, 1);
    }

    @Test void concurrentDistinctEventsCreditOnce() throws Exception {
        UUID id = create();
        assertEquals(Set.of(APPLIED, ALREADY_PAID), race(event(id), event(id)));
        checkPaid(id, 2);
    }

    Set<Ledger.Outcome> race(PaymentController.Success a, PaymentController.Success b) throws Exception {
        var gate = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> { gate.await(5, TimeUnit.SECONDS); return send(a); });
            var second = pool.submit(() -> { gate.await(5, TimeUnit.SECONDS); return send(b); });
            return Set.of(first.get(15, TimeUnit.SECONDS), second.get(15, TimeUnit.SECONDS));
        }
    }
}
