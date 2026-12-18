package dev.opspilot;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import java.util.UUID;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.RestClient;
import org.springframework.web.server.ResponseStatusException;

@SpringBootTest(properties={"spring.security.user.password=test-only-password","ops.interval=3600000"})
@Transactional
class OperationsTest {
    @MockitoBean Razorpay gateway;
    @Autowired Operations ops;
    @Autowired Ledger ledger;
    @Autowired JdbcTemplate db;
    @Autowired Reconciler worker;

    void run(UUID id) {
        db.update("UPDATE reconciliation SET due_at='2000-01-01' WHERE order_id=?",id);
        worker.tick();
    }

    @Test void signatureAndMode() {
        var test=new Razorpay(RestClient.builder(),"rzp_test_demo","test-secret");
        var signature="a0e97c03ac970674a0f08b4de493a9bd6bb47436549abe2d04f4aba0f768bbf3";
        assertTrue(test.verify("order_demo","pay_demo",signature));
        assertFalse(test.verify("order_other","pay_demo",signature));
        assertFalse(new Razorpay(RestClient.builder(),"rzp_live_demo","test-secret").enabled());
    }

    @Test void simulatedMismatchAndAudit() {
        var id=ledger.create(49900).id();
        ops.report(id,new Operations.Report(49900L));
        run(id);
        assertEquals("REVIEW",ops.detail(id).check().state());
        ledger.record("evt_"+id,id,49900,true);
        run(id);
        assertEquals("MATCHED",ops.detail(id).check().state());
        ledger.refund(id);
        assertEquals("",ops.detail(id).check().reason());
        run(id);
        assertEquals("REVIEW",ops.detail(id).check().state());
        assertTrue(ops.detail(id).audit().stream().anyMatch(a->a.action().contains("mismatch")));
        assertNotNull(ops.overview().metrics().get("converted"));
        assertNotNull(ops.overview().heartbeat());
    }

    UUID prepare() {
        var id=ledger.create(49900).id();
        when(gateway.enabled()).thenReturn(true);
        when(gateway.create(id,49900)).thenReturn("order_demo");
        ops.checkout(id);
        return id;
    }

    @Test void missingVerificationBlocksCapture() throws Exception {
        var id=prepare();
        when(gateway.payments("order_demo")).thenReturn(new ObjectMapper().readTree("""
                [{"id":"pay_demo","order_id":"order_demo","status":"captured","currency":"INR",
                "captured":true,"amount":49900,"amount_refunded":0}]
                """));
        run(id);
        assertEquals("REVIEW",ops.detail(id).check().state());
        assertEquals(0,ledger.get(id).creditCount());
        assertThrows(ResponseStatusException.class,()->ledger.record("evt_demo",id,49900,true));
        when(gateway.verify("order_demo","pay_demo","a".repeat(64))).thenReturn(true);
        ops.confirm(id,new Operations.Confirmation("pay_demo","a".repeat(64)));
        run(id);
        run(id);
        assertEquals(49900,ledger.get(id).netPaise());
        assertEquals(1,ledger.history(id).size());
        assertEquals("MATCHED",ops.detail(id).check().state());
    }

    @Test void retriesStopAndCanBeRequeued() {
        var id=prepare();
        when(gateway.payments("order_demo")).thenThrow(new IllegalStateException());
        run(id);
        assertEquals("RETRY",ops.detail(id).check().state());
        assertNotNull(ops.detail(id).check().nextCheck());
        for(int i=0;i<4;i++) run(id);
        assertEquals("EXHAUSTED",ops.detail(id).check().state());
        assertNull(ops.detail(id).check().nextCheck());
        assertEquals("QUEUED",ops.recheck(id).check().state());
        assertEquals(0,ledger.get(id).creditCount());
    }
}
