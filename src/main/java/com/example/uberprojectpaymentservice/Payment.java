package com.example.uberprojectpaymentservice;

import com.example.contracts.CurrencyCode;
import com.example.contracts.PaymentMethod;
import com.example.contracts.PaymentReason;
import com.example.contracts.PaymentStatus;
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

/** What a rider owes for one booking. The amount comes from the booking service and never changes. */
@Entity
@Getter
@Setter
public class Payment {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    private Long bookingId;
    private Long riderId;
    private Long driverId;
    @JdbcTypeCode(SqlTypes.VARCHAR)
    private PaymentReason reason;
    @JdbcTypeCode(SqlTypes.VARCHAR)
    private PaymentMethod method;
    @JdbcTypeCode(SqlTypes.VARCHAR)
    private PaymentStatus status = PaymentStatus.PENDING;
    private long amountPaise;
    @JdbcTypeCode(SqlTypes.VARCHAR)
    private CurrencyCode currency;
    /** What the platform pays on top. */
    private long discountPaise;
    private long commissionPaise;
    private long refundedPaise;
    /** The order that was paid. Empty for cash. */
    private Long paidOrderId;
    @CreationTimestamp
    private Instant createdAt;
    @UpdateTimestamp
    private Instant updatedAt;
    private Instant paidAt;
    /** Who gets the invoice, if a company pays. */
    private Long businessId;

    boolean isUnpaid() {
        return status == PaymentStatus.PENDING || status == PaymentStatus.FAILED;
    }
}
