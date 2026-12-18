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

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class PaymentsTest {
    @Autowired TestRestTemplate http;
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
