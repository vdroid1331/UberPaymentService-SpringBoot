package com.example.uberprojectpaymentservice;

import com.example.contracts.CurrencyCode;
import com.example.contracts.PaymentMethod;
import com.example.contracts.PaymentReason;
import com.example.contracts.PaymentStatus;

import java.time.Instant;

public record PaymentView(Long id, Long bookingId, PaymentReason reason, PaymentMethod method, PaymentStatus status,
                          long amountPaise, CurrencyCode currency, long discountPaise, long refundedPaise, Instant createdAt, Instant paidAt) {

    static PaymentView of(Payment p) {
        return new PaymentView(p.getId(), p.getBookingId(), p.getReason(), p.getMethod(), p.getStatus(), p.getAmountPaise(), p.getCurrency(), p.getDiscountPaise(), p.getRefundedPaise(),
                p.getCreatedAt(), p.getPaidAt());
    }
}
