package dev.opspilot;

import java.util.UUID;
import java.util.List;
import java.time.Instant;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class Ledger {
    private final JdbcTemplate db;

    public Ledger(JdbcTemplate db) {
        this.db = db;
    }

    public record Order(UUID id, long amountPaise, String status, long paidPaise, int creditCount,
                        long refundedPaise, long netPaise, Instant createdAt) {}
    public record Entry(String eventId, String kind, Instant at) {}
    public record Totals(long orders, long netPaise, long refundedPaise, long failed) {}
    public enum Outcome { APPLIED, DUPLICATE, ALREADY_PAID, FAILED, REFUNDED }
    public record Receipt(Outcome outcome, Order order) {}

    private static final RowMapper<Order> ORDER = (rs, row) -> {
        long paid = rs.getLong("paid"), refunded = rs.getLong("refunded");
        return new Order(rs.getObject("id", UUID.class), rs.getLong("amount_paise"),
                rs.getString("status"), paid, paid == 0 ? 0 : 1, refunded, paid - refunded,
                rs.getTimestamp("created_at").toInstant());
    };

    public List<Order> search(String q, String status, int page) {
        return db.query("""
                SELECT * FROM order_history h WHERE (?='' OR status=?)
                AND (?='' OR strpos(id::text, lower(?))>0 OR EXISTS (
                    SELECT 1 FROM payment_events e WHERE e.order_id=h.id
                    AND strpos(lower(e.event_id), lower(?))>0))
                ORDER BY created_at DESC, id LIMIT 10 OFFSET ?
                """, ORDER, status, status, q, q, q, page * 10L);
    }

    public Totals totals() {
        return db.queryForObject("""
                SELECT count(*), sum(paid-refunded), sum(refunded), count(*) FILTER (WHERE status='FAILED')
                FROM order_history
                """, (rs, row) -> new Totals(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4)));
    }

    public List<Entry> history(UUID id) {
        get(id);
        return db.query("""
                SELECT e.event_id, CASE WHEN e.kind='FAILURE' THEN 'FAILED'
                    WHEN c.event_id IS NULL THEN 'ALREADY_PAID' ELSE 'APPLIED' END, e.received_at
                FROM payment_events e LEFT JOIN credits c ON c.event_id=e.event_id WHERE e.order_id=?
                UNION ALL SELECT NULL, 'REFUNDED', refunded_at FROM refunds WHERE order_id=?
                ORDER BY 3 DESC
                """, (rs, row) -> new Entry(rs.getString(1), rs.getString(2),
                rs.getTimestamp(3).toInstant()), id, id);
    }

    @Transactional
    public Order create(long amount) {
        UUID id = UUID.randomUUID();
        db.update("INSERT INTO orders (id, amount_paise) VALUES (?, ?)", id, amount);
        audit(id, "ORDER_CREATED");
        return get(id);
    }

    void audit(UUID id, String action) {
        var auth = org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
        db.update("INSERT INTO operations_log(order_id,action,actor) VALUES (?,?,?)",
                id, action, auth == null ? "worker" : auth.getName());
    }

    void requireSimulation(UUID id) {
        db.queryForList("SELECT id FROM orders WHERE id=? FOR UPDATE", id);
        if (Boolean.TRUE.equals(db.queryForObject(
                "SELECT EXISTS(SELECT FROM reconciliation WHERE order_id=? AND gateway_id IS NOT NULL)",
                Boolean.class, id))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Gateway order");
        }
    }

    private Receipt receipt(UUID id, Outcome outcome) {
        audit(id, outcome.name());
        if (outcome == Outcome.REFUNDED || outcome == Outcome.APPLIED) {
            db.update("""
                    UPDATE reconciliation SET due_at=now(), state='QUEUED', reason='', checked_at=NULL, attempts=0
                    WHERE order_id=? AND gateway_id IS NULL
                    """, id);
        }
        return new Receipt(outcome, get(id));
    }

    public Order get(UUID id) {
        return db.query("SELECT * FROM order_history WHERE id=?", ORDER, id)
                .stream().findFirst().orElseThrow(() ->
                        new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown order"));
    }

    @Transactional
    public Receipt refund(UUID id) {
        requireSimulation(id);
        if (get(id).creditCount() == 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Payment required");
        }
        int rows = db.update("INSERT INTO refunds(order_id) VALUES (?) ON CONFLICT DO NOTHING", id);
        return receipt(id, rows == 1 ? Outcome.REFUNDED : Outcome.DUPLICATE);
    }

    @Transactional
    public Receipt record(String eventId, UUID orderId, long amount, boolean success) {
        requireSimulation(orderId);
        return apply(eventId, orderId, amount, success);
    }

    Receipt apply(String eventId, UUID orderId, long amount, boolean success) {
        var order = get(orderId);
        if (order.amountPaise() != amount) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Amount differs from order");
        }
        // A competing insert waits for the first transaction to commit or roll back.
        int inserted = db.update("""
                INSERT INTO payment_events (event_id, order_id, amount_paise, kind)
                VALUES (?, ?, ?, ?) ON CONFLICT (event_id) DO NOTHING
                """, eventId, orderId, amount, success ? "SUCCESS" : "FAILURE");
        if (inserted == 0) {
            var matches = db.queryForObject(
                    "SELECT order_id=? AND kind=? FROM payment_events WHERE event_id=?",
                    Boolean.class, orderId, success ? "SUCCESS" : "FAILURE", eventId);
            if (!Boolean.TRUE.equals(matches)) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Event ID already used");
            }
            return receipt(orderId, Outcome.DUPLICATE);
        }
        if (!success) {
            if (order.creditCount() != 0) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Order already settled");
            }
            return receipt(orderId, Outcome.FAILED);
        }
        int credits = db.update("""
                INSERT INTO credits (order_id, event_id) VALUES (?, ?)
                ON CONFLICT (order_id) DO NOTHING
                """, orderId, eventId);
        return receipt(orderId, credits == 1 ? Outcome.APPLIED : Outcome.ALREADY_PAID);
    }
}
