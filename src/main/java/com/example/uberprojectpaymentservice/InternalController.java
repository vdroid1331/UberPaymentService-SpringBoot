package com.example.uberprojectpaymentservice;

import com.example.contracts.RefundForRider;
import jakarta.validation.Valid;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** For other services. The gateway does not route here. */
@RestController
class InternalController {

    private final RefundService refunds;

    InternalController(RefundService refunds) {
        this.refunds = refunds;
    }

    /** Moves no money. No service can approve a refund, only staff can. */
    @PostMapping("/internal/bookings/{bookingId}/refund-requests")
    @PreAuthorize("hasRole('SERVICE')")
    RefundView requestRefund(@PathVariable Long bookingId, @Valid @RequestBody RefundForRider request) {
        return RefundView.of(refunds.requestForRider(request.riderId(), bookingId, request.amountPaise(), request.reason()), bookingId);
    }
}
