package com.example.uberprojectpaymentservice;

import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface RefundRepository extends JpaRepository<Refund, Long> {

    Optional<Refund> findByPaymentIdAndIdempotencyKey(Long paymentId, String key);

    List<Refund> findByPaymentIdAndStatusNot(Long paymentId, Refund.Status status);

    List<Refund> findTop100ByStatusOrderById(Refund.Status status);

    Slice<Refund> findByStatus(Refund.Status status, Pageable page);
}
