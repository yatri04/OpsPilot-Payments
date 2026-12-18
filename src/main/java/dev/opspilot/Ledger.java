package dev.opspilot;

import java.util.UUID;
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

    public record Order(UUID id, long amountPaise, String status, long paidPaise, int creditCount) {}
    public enum Outcome { APPLIED, DUPLICATE, ALREADY_PAID }
    public record Receipt(Outcome outcome, Order order) {}

    @Transactional
    public Order create(long amount) {
        UUID id = UUID.randomUUID();
        db.update("INSERT INTO orders (id, amount_paise) VALUES (?, ?)", id, amount);
        return get(id);
    }

    public Order get(UUID id) {
        return db.query("""
                SELECT o.amount_paise, count(c.event_id) AS credits,
                       coalesce(sum(e.amount_paise), 0) AS paid
                FROM orders o LEFT JOIN credits c ON o.id = c.order_id
                LEFT JOIN payment_events e ON c.event_id = e.event_id
                WHERE o.id = ? GROUP BY o.id
                """, (rs, row) -> new Order(id, rs.getLong("amount_paise"),
                        rs.getInt("credits") == 0 ? "PENDING" : "PAID",
                        rs.getLong("paid"), rs.getInt("credits")), id)
                .stream().findFirst().orElseThrow(() ->
                        new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown order"));
    }

    @Transactional
    public Receipt credit(String eventId, UUID orderId, long amount) {
        if (get(orderId).amountPaise() != amount) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Amount differs from order");
        }
        // A competing insert waits for the first transaction to commit or roll back.
        int inserted = db.update("""
                INSERT INTO payment_events (event_id, order_id, amount_paise)
                VALUES (?, ?, ?) ON CONFLICT (event_id) DO NOTHING
                """, eventId, orderId, amount);
        if (inserted == 0) {
            UUID original = db.queryForObject(
                    "SELECT order_id FROM payment_events WHERE event_id = ?", UUID.class, eventId);
            if (!orderId.equals(original)) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Event belongs to another order");
            }
            return new Receipt(Outcome.DUPLICATE, get(orderId));
        }
        int credits = db.update("""
                INSERT INTO credits (order_id, event_id) VALUES (?, ?)
                ON CONFLICT (order_id) DO NOTHING
                """, orderId, eventId);
        return new Receipt(credits == 1 ? Outcome.APPLIED : Outcome.ALREADY_PAID, get(orderId));
    }
}
