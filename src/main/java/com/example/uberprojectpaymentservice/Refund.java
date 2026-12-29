package com.example.uberprojectpaymentservice;

import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.annotations.UpdateTimestamp;
import org.hibernate.type.SqlTypes;

import java.time.Instant;

@Entity
@Getter
@Setter
public class Refund {

    enum Status {
        REQUESTED,
        /** Approved, but the provider has not confirmed it yet. */
        APPROVED,
        DONE,
        REJECTED
    }

    enum Source {
        STAFF,
        /** The rider, through the support chat. {@code requestedBy} is then the rider. */
        RIDER
    }

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    private Long paymentId;
    private String idempotencyKey;
    private long amountPaise;
    private String reason;
    @JdbcTypeCode(SqlTypes.VARCHAR)
    private Status status = Status.REQUESTED;
    private Long requestedBy;
    @JdbcTypeCode(SqlTypes.VARCHAR)
    private Source source = Source.STAFF;
    private Long decidedBy;
    private String providerRefundId;
    @CreationTimestamp
    private Instant createdAt;
    @UpdateTimestamp
    private Instant updatedAt;
}
