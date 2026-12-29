package com.example.uberprojectpaymentservice;

import com.example.contracts.PageOf;
import com.example.websupport.Caller;
import com.example.websupport.TableRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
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
    private final StaffPayments staff;

    PaymentController(PaymentService payments, RefundService refunds, Ledger ledger, StaffPayments staff) {
        this.payments = payments;
        this.refunds = refunds;
        this.ledger = ledger;
        this.staff = staff;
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
        Payment payment = payments.get(Caller.of(caller), bookingId);
        return new OrderView(order.getProviderOrderId(), order.getProvider(), order.getStatus().name(), payment.getAmountPaise(), payment.getCurrency());
    }

    @PostMapping("/bookings/{bookingId}/cash")
    @PreAuthorize("hasRole('DRIVER')")
    PaymentView cashReceived(Authentication caller, @PathVariable Long bookingId) {
        return PaymentView.of(payments.cashReceived(Caller.of(caller).id(), bookingId));
    }

    /** One entry for each currency they earned in. */
    @GetMapping("/earnings")
    @PreAuthorize("hasRole('DRIVER')")
    List<Ledger.Earnings> earnings(Authentication caller) {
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
        return RefundView.of(refunds.request(Caller.of(caller).id(), bookingId, request.amountPaise(), request.reason(), key), bookingId);
    }

    /** All of them, or those with one status. */
    @GetMapping("/refunds")
    @PreAuthorize("hasAuthority('refund:approve')")
    PageOf<StaffPayments.RefundRow> refunds(@RequestParam(required = false) Refund.Status status, @Valid TableRequest table) {
        return staff.refunds(status, table);
    }

    @GetMapping("/search")
    @PreAuthorize("hasAuthority('payment:view')")
    PageOf<StaffPayments.PaymentRow> search(StaffPayments.PaymentFilter filter, @Valid TableRequest table) {
        return staff.search(filter, table);
    }

    @GetMapping("/export")
    @PreAuthorize("hasAuthority('payment:view')")
    ResponseEntity<byte[]> export(Authentication authentication, StaffPayments.PaymentFilter filter, @Valid TableRequest table) {
        Caller caller = Caller.of(authentication);
        caller.requireSecondFactor();
        return staff.export(caller.id(), filter, table);
    }

    /** What happened to a payment: orders, messages from the provider, refunds and bookkeeping. */
    @GetMapping("/bookings/{bookingId}/details")
    @PreAuthorize("hasAuthority('payment:view')")
    StaffPayments.Details details(@PathVariable Long bookingId) {
        return staff.details(bookingId);
    }

    @PostMapping("/refunds/{id}/approve")
    @PreAuthorize("hasAuthority('refund:approve')")
    RefundView approve(Authentication authentication, @PathVariable Long id) {
        Caller caller = Caller.of(authentication);
        caller.requireSecondFactor();
        return refunds.view(refunds.decide(caller.id(), id, true));
    }

    @PostMapping("/refunds/{id}/reject")
    @PreAuthorize("hasAuthority('refund:approve')")
    RefundView reject(Authentication caller, @PathVariable Long id) {
        return refunds.view(refunds.decide(Caller.of(caller).id(), id, false));
    }

    record LedgerSummary(List<Ledger.Total> accounts, boolean balanced) {
    }

    @GetMapping("/ledger")
    @PreAuthorize("hasAuthority('payment:view')")
    LedgerSummary ledger() {
        return new LedgerSummary(ledger.totals(), ledger.unbalancedTransactions() == 0);
    }
}
