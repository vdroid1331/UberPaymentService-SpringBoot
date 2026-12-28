package com.example.uberprojectpaymentservice;

import org.springframework.data.jpa.repository.JpaRepository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface PaymentOrderRepository extends JpaRepository<PaymentOrder, Long> {

    Optional<PaymentOrder> findByPaymentIdAndIdempotencyKey(Long paymentId, String key);

    Optional<PaymentOrder> findFirstByPaymentIdAndStatus(Long paymentId, PaymentOrder.Status status);

    Optional<PaymentOrder> findByProviderOrderId(String providerOrderId);

    List<PaymentOrder> findTop100ByStatusAndCreatedAtBeforeOrderById(PaymentOrder.Status status, Instant before);
}
