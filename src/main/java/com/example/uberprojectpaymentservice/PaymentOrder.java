package com.example.uberprojectpaymentservice;

import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;

/** One try to pay online. */
@Entity
@Getter
@Setter
public class PaymentOrder {

    enum Status {
        OPEN,
        PAID,
        FAILED,
        EXPIRED,
        /** Paid although the ride was already paid. The money goes back. */
        PAID_TWICE,
        RETURNED
    }

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    private Long paymentId;
    private String idempotencyKey;
    private String provider;
    private String providerOrderId;
    private String providerPaymentId;
    @JdbcTypeCode(SqlTypes.VARCHAR)
    private Status status = Status.OPEN;
    @CreationTimestamp
    private Instant createdAt;
}
