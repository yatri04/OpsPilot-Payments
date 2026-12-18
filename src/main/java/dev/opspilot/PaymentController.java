package dev.opspilot;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.util.UUID;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api")
public class PaymentController {
    private final Ledger ledger;

    public PaymentController(Ledger ledger) {
        this.ledger = ledger;
    }

    record NewOrder(@Positive @Max(9999999999L) long amountPaise) {}
    record Success(@NotNull @Pattern(regexp = "[a-zA-Z0-9_-]{1,100}") String eventId,
                   @NotNull UUID orderId, @Positive long amountPaise) {}

    @PostMapping("/orders")
    @ResponseStatus(HttpStatus.CREATED)
    Ledger.Order create(@Valid @RequestBody NewOrder request) {
        return ledger.create(request.amountPaise());
    }

    @GetMapping("/orders/{id}")
    Ledger.Order get(@PathVariable UUID id) {
        return ledger.get(id);
    }

    @PostMapping("/events/payment-succeeded")
    Ledger.Receipt success(@Valid @RequestBody Success event) {
        return ledger.record(event.eventId(), event.orderId(), event.amountPaise(), true);
    }

    @PostMapping("/events/payment-failed")
    Ledger.Receipt failure(@Valid @RequestBody Success event) {
        return ledger.record(event.eventId(), event.orderId(), event.amountPaise(), false);
    }

    @PostMapping("/orders/{id}/refund")
    Ledger.Receipt refund(@PathVariable UUID id) {
        return ledger.refund(id);
    }

    @GetMapping("/orders")
    List<Ledger.Order> orders(@RequestParam(defaultValue = "") @Size(max=100) String q,
                              @RequestParam(defaultValue = "") @Pattern(regexp="|PAID|PENDING|FAILED|REFUNDED") String status,
                              @RequestParam(defaultValue = "0") @Min(0) int page) {
        return ledger.search(q.trim(), status, page);
    }

    @GetMapping("/orders/{id}/history")
    List<Ledger.Entry> history(@PathVariable UUID id) {
        return ledger.history(id);
    }

    @GetMapping("/summary")
    Ledger.Totals summary() {
        return ledger.totals();
    }
}
