package com.example.uberprojectpaymentservice;

import com.example.contracts.PageOf;
import com.example.contracts.PaymentMethod;
import com.example.contracts.PaymentRequested;
import com.example.contracts.PaymentStatus;
import com.example.contracts.PaymentStatusChanged;
import com.example.contracts.Topics;
import com.example.kafkasupport.Inbox;
import com.example.kafkasupport.Outbox;
import com.example.websupport.Caller;
import jakarta.persistence.EntityManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;

/** Every change locks the payment first. After that it reads what others just saved, so nothing can be paid or refunded twice. */
@Service
@Transactional(isolation = Isolation.READ_COMMITTED)
public class PaymentService {

    private static final Logger log = LoggerFactory.getLogger(PaymentService.class);

    private final PaymentRepository payments;
    private final PaymentOrderRepository orders;
    private final PaymentProvider provider;
    private final Ledger ledger;
    private final Outbox outbox;
    private final Inbox inbox;
    private final PaymentSettings settings;
    private final JdbcClient db;
    private final EntityManager entities;

    PaymentService(PaymentRepository payments, PaymentOrderRepository orders, PaymentProvider provider, Ledger ledger, Outbox outbox, Inbox inbox,
                   PaymentSettings settings, JdbcClient db, EntityManager entities) {
        this.payments = payments;
        this.orders = orders;
        this.provider = provider;
        this.ledger = ledger;
        this.outbox = outbox;
        this.inbox = inbox;
        this.settings = settings;
        this.db = db;
        this.entities = entities;
    }

    @KafkaListener(topics = Topics.PAYMENT_REQUESTED)
    public void onPaymentRequested(PaymentRequested event) {
        if (!inbox.isNew(event) || payments.findByBookingId(event.bookingId()).isPresent()) {
            return;
        }
        Payment payment = new Payment();
        payment.setBookingId(event.bookingId());
        payment.setRiderId(event.riderId());
        payment.setDriverId(event.driverId());
        payment.setReason(event.reason());
        payment.setMethod(event.method());
        payment.setAmountPaise(event.amountPaise());
        payment.setCurrency(event.currency());
        payment.setDiscountPaise(event.discountPaise());
        payment.setBusinessId(event.businessId());
        payment.setCommissionPaise(settings.commissionOf(event.amountPaise() + event.discountPaise()));
        payments.save(payment);
        if (event.method() == PaymentMethod.BUSINESS || event.amountPaise() == 0) {
            markPaid(payment, null); // on the next invoice, or nothing is left to pay
        } else {
            publish(payment);
        }
    }

    /**
     * Starts a payment, or returns the one that is already running, so a double tap cannot create two.
     * The provider is called while the payment is locked, which only makes a second tap wait.
     */
    public PaymentOrder pay(Long riderId, Long bookingId, String idempotencyKey) {
        Payment payment = payments.lockByBookingId(bookingId).filter(p -> p.getRiderId().equals(riderId)).orElseThrow(() -> notFound(bookingId));
        return orders.findByPaymentIdAndIdempotencyKey(payment.getId(), idempotencyKey)
                .or(() -> orders.findFirstByPaymentIdAndStatus(payment.getId(), PaymentOrder.Status.OPEN))
                .orElseGet(() -> newOrder(payment, idempotencyKey));
    }

    private PaymentOrder newOrder(Payment payment, String idempotencyKey) {
        if (!payment.isUnpaid()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "This ride is already paid.");
        }
        PaymentOrder order = new PaymentOrder();
        order.setPaymentId(payment.getId());
        order.setIdempotencyKey(idempotencyKey);
        order.setProvider(provider.name());
        order.setProviderOrderId(provider.createOrder(payment.getAmountPaise(), payment.getCurrency()));
        if (payment.getStatus() == PaymentStatus.FAILED) {
            payment.setStatus(PaymentStatus.PENDING);
            publish(payment);
        }
        return orders.save(order);
    }

    /** Only for a ride that was booked with cash. Confirming twice is harmless. */
    public Payment cashReceived(Long driverId, Long bookingId) {
        Payment payment = payments.lockByBookingId(bookingId).filter(p -> p.getDriverId().equals(driverId)).orElseThrow(() -> notFound(bookingId));
        if (payment.getMethod() != PaymentMethod.CASH) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "This ride is paid online.");
        }
        if (payment.isUnpaid()) {
            markPaid(payment, null);
        }
        return payment;
    }

    public void onWebhook(PaymentProvider.Webhook webhook) {
        PaymentProvider.Result result = webhook.result();
        boolean isNew = db.sql("""
                insert ignore into provider_event (event_id, provider_order_id, provider_payment_id, state, amount_paise, received_at)
                values (?, ?, ?, ?, ?, utc_timestamp(6))""")
                .params(webhook.eventId(), result.orderId(), result.paymentId(), result.state().name(), result.amountPaise()).update() == 1;
        if (isNew) {
            settle(result);
        }
    }

    /** Applies what the provider says about an order. Safe to repeat, and in any order. */
    public void settle(PaymentProvider.Result result) {
        Long paymentId = orders.findByProviderOrderId(result.orderId()).map(PaymentOrder::getPaymentId).orElse(null);
        if (paymentId == null) {
            log.warn("Unknown order {}", result.orderId());
            return;
        }
        Payment payment = payments.lock(paymentId).orElseThrow();
        PaymentOrder order = fresh(result.orderId());
        if (result.state() == PaymentProvider.State.PAID) {
            if (result.amountPaise() != payment.getAmountPaise() || result.currency() != payment.getCurrency()) {
                log.error("Payment {}: the provider reports {} {} instead of {} {}", paymentId, result.amountPaise(), result.currency(), payment.getAmountPaise(), payment.getCurrency());
                return;
            }
            if (order.getProviderPaymentId() != null) {
                return; // known already
            }
            order.setProviderPaymentId(result.paymentId());
            if (payment.isUnpaid()) {
                order.setStatus(PaymentOrder.Status.PAID);
                payment.setMethod(PaymentMethod.ONLINE); // also when the rider first wanted to pay cash
                markPaid(payment, order);
            } else {
                order.setStatus(PaymentOrder.Status.PAID_TWICE);
                log.warn("Payment {} was paid twice, returning order {}", paymentId, order.getId());
            }
        } else if (result.state() == PaymentProvider.State.FAILED) {
            close(payment, order, PaymentOrder.Status.FAILED);
        }
    }

    /** The provider never got an answer from the rider. If the money arrives later after all, {@link #settle} still accepts it. */
    public void expire(PaymentOrder stale) {
        Payment payment = payments.lock(stale.getPaymentId()).orElseThrow();
        close(payment, fresh(stale.getProviderOrderId()), PaymentOrder.Status.EXPIRED);
    }

    private void close(Payment payment, PaymentOrder order, PaymentOrder.Status status) {
        if (order.getStatus() != PaymentOrder.Status.OPEN) {
            return;
        }
        order.setStatus(status);
        if (payment.getStatus() == PaymentStatus.PENDING) {
            payment.setStatus(PaymentStatus.FAILED);
            publish(payment);
        }
    }

    private PaymentOrder fresh(String providerOrderId) {
        PaymentOrder order = orders.findByProviderOrderId(providerOrderId).orElseThrow();
        entities.refresh(order); // it was loaded before the lock
        return order;
    }

    private void markPaid(Payment payment, PaymentOrder order) {
        payment.setStatus(PaymentStatus.PAID);
        payment.setPaidAt(Instant.now());
        payment.setPaidOrderId(order == null ? null : order.getId());
        ledger.paid(payment);
        publish(payment);
    }

    void publish(Payment payment) {
        outbox.add(PaymentStatusChanged.of(payment.getBookingId(), payment.getRiderId(), payment.getDriverId(), payment.getStatus(),
                payment.getAmountPaise(), payment.getRefundedPaise(), payment.getCurrency()));
    }

    /** Someone else's payment looks the same as one that does not exist. */
    @Transactional(readOnly = true)
    public Payment get(Caller caller, Long bookingId) {
        return payments.findByBookingId(bookingId).filter(p -> caller.has("payment:view")
                || caller.has("ROLE_RIDER") && caller.is(p.getRiderId()) || caller.has("ROLE_DRIVER") && caller.is(p.getDriverId()))
                .orElseThrow(() -> notFound(bookingId));
    }

    @Transactional(readOnly = true)
    public PageOf<PaymentView> all(Caller caller, int page, int size) {
        Pageable request = PageRequest.of(page, size, Sort.by("id").descending());
        Slice<Payment> found = caller.has("payment:view") ? payments.findAllSlices(request) : payments.findByRiderId(caller.id(), request);
        return new PageOf<>(found.getContent().stream().map(PaymentView::of).toList(), page, found.hasNext());
    }

    static ResponseStatusException notFound(Long bookingId) {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "No payment for booking " + bookingId);
    }
}
