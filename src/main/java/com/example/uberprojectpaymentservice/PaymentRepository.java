package com.example.uberprojectpaymentservice;

import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

import java.util.Optional;

public interface PaymentRepository extends JpaRepository<Payment, Long> {

    /** Everything that changes a payment takes this lock first, so changes happen one after the other. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from Payment p where p.id = :id")
    Optional<Payment> lock(Long id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from Payment p where p.bookingId = :bookingId")
    Optional<Payment> lockByBookingId(Long bookingId);

    @Query("select r.paymentId from Refund r where r.id = :refundId")
    Optional<Long> findPaymentOfRefund(Long refundId);

    Optional<Payment> findByBookingId(Long bookingId);

    Slice<Payment> findByRiderId(Long riderId, Pageable page);

    @Query("select p from Payment p")
    Slice<Payment> findAllSlices(Pageable page);
}
