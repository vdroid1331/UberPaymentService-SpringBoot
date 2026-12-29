package com.example.uberprojectpaymentservice;

import com.example.contracts.Flag;
import com.example.contracts.PaymentMethod;
import com.example.contracts.PaymentStatus;
import com.example.kafkasupport.AuditLog;
import com.example.websupport.Flags;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.util.Optional;

/** Support asks for a refund, finance approves it. Together the refunds of a payment are never more than what was paid. */
@Service
public class RefundService {

    private static final Logger log = LoggerFactory.getLogger(RefundService.class);

    private static final String RIDER_KEY = "rider";

    private final PaymentRepository payments;
    private final PaymentOrderRepository orders;
    private final RefundRepository refunds;
    private final PaymentProvider provider;
    private final PaymentService paymentService;
    private final Ledger ledger;
    private final AuditLog audit;
    private final Flags flags;
    private final TransactionTemplate transaction;

    RefundService(PaymentRepository payments, PaymentOrderRepository orders, RefundRepository refunds, PaymentProvider provider,
                  PaymentService paymentService, Ledger ledger, AuditLog audit, Flags flags, PlatformTransactionManager transactions) {
        this.payments = payments;
        this.orders = orders;
        this.refunds = refunds;
        this.provider = provider;
        this.paymentService = paymentService;
        this.ledger = ledger;
        this.audit = audit;
        this.flags = flags;
        this.transaction = new TransactionTemplate(transactions);
        this.transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    public Refund request(Long staffId, Long bookingId, long amountPaise, String reason, String idempotencyKey) {
        return transaction.execute(status -> {
            Payment payment = payments.lockByBookingId(bookingId).orElseThrow(() -> PaymentService.notFound(bookingId));
            Optional<Refund> same = refunds.findByPaymentIdAndIdempotencyKey(payment.getId(), idempotencyKey);
            if (same.isPresent()) {
                return same.get();
            }
            Refund refund = save(payment, staffId, amountPaise, reason, idempotencyKey, Refund.Source.STAFF);
            audit.entry(staffId, "refund.request", "refund:" + refund.getId()).change("bookingId", null, bookingId).change("amountPaise", null, amountPaise).note(reason).save();
            return refund;
        });
    }

    /**
     * What a rider asks for in the support chat. Only a request: staff with {@code refund:approve} decide as for any other.
     * There is one per ride, so asking again returns the first one.
     *
     * @param amountPaise empty for everything that is left
     */
    public Refund requestForRider(Long riderId, Long bookingId, Long amountPaise, String reason) {
        return transaction.execute(status -> {
            Payment payment = payments.lockByBookingId(bookingId).filter(p -> riderId.equals(p.getRiderId())).orElseThrow(() -> PaymentService.notFound(bookingId));
            return refunds.findByPaymentIdAndIdempotencyKey(payment.getId(), RIDER_KEY)
                    .orElseGet(() -> save(payment, riderId, amountPaise, reason, RIDER_KEY, Refund.Source.RIDER));
        });
    }

    private Refund save(Payment payment, Long requestedBy, Long amountPaise, String reason, String idempotencyKey, Refund.Source source) {
        if (payment.isUnpaid()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "This ride is not paid yet.");
        }
        if (payment.getMethod() == PaymentMethod.CASH) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "This ride was paid in cash, so the provider cannot refund it.");
        }
        long others = refunds.findByPaymentIdAndStatusNot(payment.getId(), Refund.Status.REJECTED).stream().mapToLong(Refund::getAmountPaise).sum();
        long left = payment.getAmountPaise() - others;
        long amount = amountPaise == null ? left : amountPaise;
        if (left == 0 || amount > left) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "This is more than what is left of the payment.");
        }
        Refund refund = new Refund();
        refund.setPaymentId(payment.getId());
        refund.setIdempotencyKey(idempotencyKey);
        refund.setAmountPaise(amount);
        refund.setReason(reason);
        refund.setRequestedBy(requestedBy);
        refund.setSource(source);
        return refunds.save(refund);
    }

    /** Repeating the same decision is harmless. */
    public Refund decide(Long staffId, Long refundId, boolean approve) {
        transaction.executeWithoutResult(status -> {
            Refund refund = lock(refundId);
            boolean approved = refund.getStatus() == Refund.Status.APPROVED || refund.getStatus() == Refund.Status.DONE;
            if (refund.getStatus() == Refund.Status.REQUESTED) {
                if (approve && flags.isOn(Flag.REFUND_BY_TWO_PEOPLE) && refund.getRequestedBy().equals(staffId)) {
                    throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Someone else has to approve a refund you asked for.");
                }
                refund.setStatus(approve ? Refund.Status.APPROVED : Refund.Status.REJECTED);
                refund.setDecidedBy(staffId);
                audit.entry(staffId, approve ? "refund.approve" : "refund.reject", "refund:" + refundId).change("status", Refund.Status.REQUESTED, refund.getStatus()).save();
            } else if (approved != approve) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "This refund was already decided.");
            }
        });
        if (approve) {
            try {
                send(refundId);
            } catch (RuntimeException ex) {
                log.warn("Refund {} is approved and will be sent later: {}", refundId, ex.toString());
            }
        }
        return refunds.findById(refundId).orElseThrow();
    }

    /** If this stops halfway, it is repeated later with the same key, so the provider does not refund twice. */
    void send(Long refundId) {
        Refund refund = refunds.findById(refundId).orElseThrow();
        if (refund.getStatus() != Refund.Status.APPROVED) {
            return;
        }
        Payment paid = payments.findById(refund.getPaymentId()).orElseThrow();
        // A company pays later, so it gets the refund on its next invoice
        String providerRefund = paid.getMethod() == PaymentMethod.BUSINESS ? null
                : provider.refund(orders.findById(paid.getPaidOrderId()).orElseThrow().getProviderPaymentId(), refund.getAmountPaise(), "refund-" + refundId);
        transaction.executeWithoutResult(status -> {
            Refund current = lock(refundId);
            if (current.getStatus() != Refund.Status.APPROVED) {
                return;
            }
            Payment payment = payments.findById(current.getPaymentId()).orElseThrow();
            current.setStatus(Refund.Status.DONE);
            current.setProviderRefundId(providerRefund);
            ledger.refunded(payment, current);
            payment.setRefundedPaise(payment.getRefundedPaise() + current.getAmountPaise());
            payment.setStatus(payment.getRefundedPaise() == payment.getAmountPaise() ? PaymentStatus.REFUNDED : PaymentStatus.PARTIALLY_REFUNDED);
            paymentService.publish(payment);
        });
    }

    /** Money for a ride that was already paid. It never was income, so it does not appear in the ledger. */
    void giveBack(PaymentOrder order) {
        Payment payment = payments.findById(order.getPaymentId()).orElseThrow();
        provider.refund(order.getProviderPaymentId(), payment.getAmountPaise(), "paid-twice-" + order.getId());
        order.setStatus(PaymentOrder.Status.RETURNED);
        orders.save(order);
    }

    /** Locks the payment, then reads the refund, so it is up to date. */
    private Refund lock(Long refundId) {
        Long paymentId = payments.findPaymentOfRefund(refundId).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Refund " + refundId + " not found"));
        payments.lock(paymentId).orElseThrow();
        return refunds.findById(refundId).orElseThrow();
    }

    RefundView view(Refund refund) {
        return RefundView.of(refund, payments.findById(refund.getPaymentId()).orElseThrow().getBookingId());
    }
}
