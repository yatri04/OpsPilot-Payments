package dev.opspilot;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.RestClientException;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.*;

@RestController
@RequestMapping("/api/ops")
public class Operations {
    private final JdbcTemplate db;
    private final Ledger ledger;
    private final Razorpay gateway;
    private final Reconciler worker;

    Operations(JdbcTemplate db, Ledger ledger, Razorpay gateway, Reconciler worker) {
        this.db=db;
        this.ledger=ledger;
        this.gateway=gateway;
        this.worker=worker;
    }

    record Report(@NotNull @Min(0) @Max(9999999999L) Long netPaise) {}
    record Confirmation(@NotNull @Pattern(regexp="pay_[a-zA-Z0-9]{1,80}") String paymentId,
                        @NotNull @Pattern(regexp="[a-fA-F0-9]{64}") String signature) {}
    record Check(UUID id,String gatewayId,Long reported,String state,String reason,int attempts,
                 Instant checkedAt,Instant nextCheck,long netPaise) {}
    record Audit(UUID id,String action,String actor,Instant at) {}
    record Overview(boolean enabled, Instant heartbeat, Map<String,Object> metrics,
                    List<Check> checks,List<Audit> audit) {}
    record Detail(String key, Check check, List<Audit> audit) {}

    private List<Check> checks(UUID id) {
        return db.query("""
                SELECT order_id,gateway_id,reported,state,reason,attempts,checked_at,due_at,paid-refunded
                FROM reconciliation JOIN order_history ON id=order_id WHERE (?::uuid IS NULL OR order_id=?)
                ORDER BY (state IN ('REVIEW','EXHAUSTED')) DESC, checked_at DESC LIMIT 50
                """,(rs,i)->new Check(rs.getObject(1,UUID.class),rs.getString(2),rs.getObject(3,Long.class),
                rs.getString(4),rs.getString(5),rs.getInt(6),
                rs.getTimestamp(7)==null ? null : rs.getTimestamp(7).toInstant(),
                rs.getTimestamp(8)==null ? null : rs.getTimestamp(8).toInstant(),rs.getLong(9)),id,id);
    }

    private List<Audit> audit(UUID id) {
        return db.query("""
                SELECT order_id,action,actor,occurred_at FROM operations_log
                WHERE (?::uuid IS NULL OR order_id=?) ORDER BY seq DESC LIMIT 50
                """,(rs,i)->new Audit(rs.getObject(1,UUID.class),rs.getString(2),
                rs.getString(3),rs.getTimestamp(4).toInstant()),id,id);
    }

    @GetMapping
    Overview overview() {
        var metrics = db.queryForMap("""
                SELECT count(*) AS orders, count(*) FILTER(WHERE paid>0) AS converted,
                coalesce(sum(paid-refunded),0) AS net,
                (SELECT count(*) FROM reconciliation WHERE state IN ('REVIEW','EXHAUSTED')) AS review,
                (SELECT count(*) FROM reconciliation WHERE state IN ('RETRY','QUEUED')) AS pending
                FROM order_history WHERE created_at>=now()-interval '7 days'
                """);
        return new Overview(gateway.enabled(),worker.heartbeat(),metrics,checks(null),audit(null));
    }

    @GetMapping("/{id}")
    Detail detail(@PathVariable UUID id) {
        ledger.get(id);
        return new Detail(gateway.publicKey(),checks(id).stream().findFirst().orElse(null),audit(id));
    }

    @PostMapping("/{id}/report")
    @Transactional
    Detail report(@PathVariable UUID id,@Valid @RequestBody Report report) {
        ledger.requireSimulation(id);
        ledger.get(id);
        db.update("""
                INSERT INTO reconciliation(order_id,reported) VALUES (?,?)
                ON CONFLICT(order_id) DO UPDATE SET reported=excluded.reported, state='QUEUED',
                reason='', attempts=0,due_at=now(),checked_at=NULL
                """,id,report.netPaise());
        ledger.audit(id,"REPORTED "+report.netPaise()+" paise");
        return detail(id);
    }

    @PostMapping("/{id}/checkout")
    @Transactional
    Detail checkout(@PathVariable UUID id) {
        if (!gateway.enabled()) throw new ResponseStatusException(SERVICE_UNAVAILABLE);
        ledger.requireSimulation(id);
        var order=ledger.get(id);
        if (!order.status().equals("PENDING") || !checks(id).isEmpty() || order.amountPaise()<100)
            throw new ResponseStatusException(CONFLICT);
        String external;
        try {
            external=gateway.create(id,order.amountPaise());
        } catch (RestClientException | IllegalStateException ex) {
            throw new ResponseStatusException(BAD_GATEWAY);
        }
        db.update("""
                INSERT INTO reconciliation(order_id,gateway_id,due_at)
                VALUES (?,?,now()+interval '60 seconds')
                """,id,external);
        ledger.audit(id,"TEST_CHECKOUT_CREATED");
        return detail(id);
    }

    @PostMapping("/{id}/confirm")
    @Transactional
    Detail confirm(@PathVariable UUID id,@Valid @RequestBody Confirmation body) {
        var external=db.queryForList("""
                SELECT gateway_id FROM reconciliation WHERE order_id=? AND gateway_id IS NOT NULL FOR UPDATE
                """,String.class,id);
        if (external.isEmpty() || !gateway.verify(external.get(0),body.paymentId(),body.signature()))
            throw new ResponseStatusException(BAD_REQUEST);
        if (db.update("""
                UPDATE reconciliation SET payment_id=? WHERE order_id=? AND (payment_id IS NULL OR payment_id=?)
                """,body.paymentId(),id,body.paymentId())==0) throw new ResponseStatusException(CONFLICT);
        ledger.audit(id,"SIGNATURE_VERIFIED");
        return recheck(id);
    }

    @PostMapping("/{id}/recheck")
    @Transactional
    Detail recheck(@PathVariable UUID id) {
        if (db.update("""
                UPDATE reconciliation SET attempts=0,due_at=now(),state='QUEUED',reason='' WHERE order_id=?
                """,id)==0) throw new ResponseStatusException(NOT_FOUND);
        ledger.audit(id,"CHECK_QUEUED");
        return detail(id);
    }
}
