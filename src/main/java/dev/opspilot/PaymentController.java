package dev.opspilot;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api")
public class PaymentController {
    private final Ledger ledger;

    public PaymentController(Ledger ledger) {
        this.ledger = ledger;
    }

    record NewOrder(@Positive long amountPaise) {}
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
        return ledger.credit(event.eventId(), event.orderId(), event.amountPaise());
    }
}
