package com.example.uberprojectpaymentservice;

import com.example.websupport.Caller;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** Stands in for the provider's payment page. The rider chooses what should happen. */
@RestController
@Profile("!production")
class MockCheckoutController {

    record Choice(@NotNull MockPaymentProvider.Outcome outcome) {
    }

    private final MockPaymentProvider provider;
    private final PaymentOrderRepository orders;
    private final PaymentRepository payments;

    MockCheckoutController(MockPaymentProvider provider, PaymentOrderRepository orders, PaymentRepository payments) {
        this.provider = provider;
        this.orders = orders;
        this.payments = payments;
    }

    @PostMapping("/api/v1/payments/mock-checkout/{orderId}")
    @ResponseStatus(HttpStatus.ACCEPTED)
    @PreAuthorize("hasRole('RIDER')")
    void choose(Authentication caller, @PathVariable String orderId, @Valid @RequestBody Choice choice) {
        orders.findByProviderOrderId(orderId).flatMap(order -> payments.findById(order.getPaymentId())).filter(p -> Caller.of(caller).is(p.getRiderId()))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Order not found"));
        if (!provider.checkout(orderId, choice.outcome())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "This order is already finished.");
        }
    }
}
