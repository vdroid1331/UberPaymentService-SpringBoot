package com.example.uberprojectpaymentservice;

import java.time.Instant;

public record RefundView(Long id, Long bookingId, long amountPaise, String reason, String status, Long requestedBy, Long decidedBy, Instant createdAt) {

    static RefundView of(Refund r, Long bookingId) {
        return new RefundView(r.getId(), bookingId, r.getAmountPaise(), r.getReason(), r.getStatus().name(), r.getRequestedBy(), r.getDecidedBy(), r.getCreatedAt());
    }
}
