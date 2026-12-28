package com.example.uberprojectpaymentservice;

import com.example.contracts.PageOf;
import com.example.websupport.Caller;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** A payment is found by its booking. The amount is never accepted from the browser. */
@RestController
@RequestMapping("/api/v1/payments")
class PaymentController {

    private static final String KEY = "Idempotency-Key";

    private final PaymentService payments;
    private final RefundService refunds;
    private final Ledger ledger;

    PaymentController(PaymentService payments, RefundService refunds, Ledger ledger) {
        this.payments = payments;
        this.refunds = refunds;
        this.ledger = ledger;
    }

    @GetMapping
    @PreAuthorize("hasRole('RIDER') or hasAuthority('payment:view')")
    PageOf<PaymentView> all(Authentication caller, @RequestParam(defaultValue = "0") @Min(0) int page,
                            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        return payments.all(Caller.of(caller), page, size);
    }

    @GetMapping("/bookings/{bookingId}")
    @PreAuthorize("hasRole('RIDER') or hasRole('DRIVER') or hasAuthority('payment:view')")
    PaymentView get(Authentication caller, @PathVariable Long bookingId) {
        return PaymentView.of(payments.get(Caller.of(caller), bookingId));
    }

    /** The app makes up the key once per payment screen and sends the same one when it repeats the request. */
    @PostMapping("/bookings/{bookingId}/orders")
    @PreAuthorize("hasRole('RIDER')")
    OrderView pay(Authentication caller, @PathVariable Long bookingId, @RequestHeader(KEY) @NotBlank @Size(max = 64) String key) {
        PaymentOrder order = payments.pay(Caller.of(caller).id(), bookingId, key);
        return new OrderView(order.getProviderOrderId(), order.getProvider(), order.getStatus().name(), payments.get(Caller.of(caller), bookingId).getAmountPaise());
    }

    @PostMapping("/bookings/{bookingId}/cash")
    @PreAuthorize("hasRole('DRIVER')")
    PaymentView cashReceived(Authentication caller, @PathVariable Long bookingId) {
        return PaymentView.of(payments.cashReceived(Caller.of(caller).id(), bookingId));
    }

    @GetMapping("/earnings")
    @PreAuthorize("hasRole('DRIVER')")
    Ledger.Earnings earnings(Authentication caller) {
        return ledger.earnings(Caller.of(caller).id());
    }

    /** Totals per day, for the last week or month. */
    @GetMapping("/earnings/days")
    @PreAuthorize("hasRole('DRIVER')")
    List<Ledger.Day> earningsPerDay(Authentication caller, @RequestParam(defaultValue = "7") @Min(1) @Max(92) int days) {
        return ledger.days(Caller.of(caller).id(), days);
    }

    @PostMapping("/bookings/{bookingId}/refunds")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAuthority('support:handle') or hasAuthority('refund:approve')")
    RefundView requestRefund(Authentication caller, @PathVariable Long bookingId, @RequestHeader(KEY) @NotBlank @Size(max = 64) String key,
                             @Valid @RequestBody RefundRequest request) {
        return RefundView.of(refunds.request(Caller.of(caller).id(), bookingId, request.amountPaise(), request.reason(), key));
    }

    @GetMapping("/refunds")
    @PreAuthorize("hasAuthority('refund:approve')")
    PageOf<RefundView> refunds(@RequestParam(defaultValue = "REQUESTED") Refund.Status status, @RequestParam(defaultValue = "0") @Min(0) int page,
                               @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        return refunds.all(status, page, size);
    }

    @PostMapping("/refunds/{id}/approve")
    @PreAuthorize("hasAuthority('refund:approve')")
    RefundView approve(Authentication caller, @PathVariable Long id) {
        return RefundView.of(refunds.decide(Caller.of(caller).id(), id, true));
    }

    @PostMapping("/refunds/{id}/reject")
    @PreAuthorize("hasAuthority('refund:approve')")
    RefundView reject(Authentication caller, @PathVariable Long id) {
        return RefundView.of(refunds.decide(Caller.of(caller).id(), id, false));
    }

    record LedgerSummary(List<Ledger.Total> accounts, boolean balanced) {
    }

    @GetMapping("/ledger")
    @PreAuthorize("hasAuthority('payment:view')")
    LedgerSummary ledger() {
        return new LedgerSummary(ledger.totals(), ledger.unbalancedTransactions() == 0);
    }
}
