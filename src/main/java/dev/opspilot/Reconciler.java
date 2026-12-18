package dev.opspilot;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.RestClientException;

@Service
class Reconciler {
    private final JdbcTemplate db;
    private final Ledger ledger;
    private final Razorpay gateway;
    private volatile java.time.Instant heartbeat;

    public java.time.Instant heartbeat() { return heartbeat; }

    Reconciler(JdbcTemplate db, Ledger ledger, Razorpay gateway) {
        this.db = db;
        this.ledger = ledger;
        this.gateway = gateway;
    }

    record Job(UUID id, String external, String payment, Long reported, int attempts) {}

    // A crash rolls back both the claim and any ledger write. One bounded request per transaction.
    @Scheduled(fixedDelayString = "${ops.interval:4000}", initialDelayString = "${ops.interval:4000}")
    @Transactional
    public void tick() {
        var jobs = db.query("""
                SELECT order_id,gateway_id,payment_id,reported,attempts FROM reconciliation r
                JOIN orders o ON o.id=r.order_id WHERE due_at <= now()
                ORDER BY due_at LIMIT 1 FOR UPDATE OF o,r SKIP LOCKED
                """, (rs,i) -> new Job(rs.getObject(1,UUID.class),rs.getString(2),rs.getString(3),
                rs.getObject(4,Long.class),rs.getInt(5)));
        heartbeat = java.time.Instant.now();
        if (!jobs.isEmpty()) process(jobs.get(0));
    }

    private void process(Job job) {
        var order = ledger.get(job.id());
        if (job.external() == null) {
            compare(job,order,job.reported());
            return;
        }
        if (!gateway.enabled()) {
            finish(job,"REVIEW","Test keys unavailable",null,null);
            return;
        }
        JsonNode items;
        try {
            items = gateway.payments(job.external());
        } catch (RestClientException | IllegalStateException e) {
            retry(job,"Gateway unavailable");
            return;
        }
        JsonNode captured = null;
        boolean failed = false;
        for (var p : items) {
            String status = p.path("status").asText();
            if ("failed".equals(status)) failed = true;
            if (!"captured".equals(status) && !"refunded".equals(status)) continue;
            if (captured != null || !job.external().equals(p.path("order_id").asText())
                    || !"INR".equals(p.path("currency").asText())
                    || !p.path("amount").isIntegralNumber() || p.path("amount").asLong()!=order.amountPaise()
                    || !p.path("captured").asBoolean() || !p.path("amount_refunded").isIntegralNumber()) {
                finish(job,"REVIEW","Unexpected gateway payment",null,null);
                return;
            }
            captured = p;
        }
        if (captured == null) {
            if (order.creditCount()>0) finish(job,"REVIEW","Missing capture",0L,null);
            else retry(job,failed ? "Failed attempt, no capture" : "Awaiting capture");
            return;
        }
        long returned = captured.get("amount_refunded").asLong();
        if (returned < 0 || returned > order.amountPaise()) {
            finish(job,"REVIEW","Invalid refund amount",null,null);
            return;
        }
        long net = order.amountPaise() - returned;
        if (job.payment()==null || !job.payment().equals(captured.path("id").asText())) {
            finish(job,"REVIEW","Missing verified checkout",net,null);
            return;
        }
        if (order.creditCount()==0 && returned==0 && "captured".equals(captured.path("status").asText())) {
            // Colon separates this namespace from validated simulator event IDs.
            order = ledger.apply("rzp:"+job.payment(),job.id(),order.amountPaise(),true).order();
        }
        if (returned>0) finish(job,"REVIEW","Gateway refund",net,null);
        else compare(job,order,net);
    }

    private void compare(Job job, Ledger.Order order, long reported) {
        boolean match = reported == order.netPaise();
        finish(job,match ? "MATCHED" : "REVIEW",match ? "Net matches" : "Net mismatch",
                reported,match && job.external()!=null ? 3600 : null);
    }

    private void retry(Job job,String reason) {
        int n = job.attempts();
        finish(job,n>=4 ? "EXHAUSTED" : "RETRY",reason,null,n>=4 ? null : 15 * (1 << n));
    }

    private void finish(Job job,String state,String reason,Long reported,Integer seconds) {
        db.update("""
                UPDATE reconciliation SET state=?,reason=?,reported=?,checked_at=clock_timestamp(),
                attempts=?,due_at=clock_timestamp() + (?::integer * interval '1 second') WHERE order_id=?
                """,state,reason,reported,state.equals("MATCHED") ? 0 : job.attempts()+1,seconds,job.id());
        ledger.audit(job.id(),state+" · "+reason);
    }
}
