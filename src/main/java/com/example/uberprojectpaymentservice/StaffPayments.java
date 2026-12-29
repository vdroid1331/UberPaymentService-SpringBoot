package com.example.uberprojectpaymentservice;

import com.example.contracts.CurrencyCode;
import com.example.contracts.PageOf;
import com.example.contracts.PaymentMethod;
import com.example.contracts.PaymentReason;
import com.example.contracts.PaymentStatus;
import com.example.kafkasupport.AuditLog;
import com.example.websupport.TableQuery;
import com.example.websupport.TableRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;

/** For staff who look into a payment. They can only read here: money moves by paying or by refunds, never by editing. */
@Service
class StaffPayments {

    record PaymentFilter(String q, PaymentStatus status, PaymentMethod method, Long riderId, Long driverId, Long businessId, Instant from, Instant to) {
    }

    record PaymentRow(Long id, Long bookingId, Long riderId, Long driverId, PaymentReason reason, PaymentMethod method, PaymentStatus status, long amountPaise, CurrencyCode currency,
                      long discountPaise, long commissionPaise, long refundedPaise, Long businessId, Instant createdAt, Instant paidAt) {
    }

    record RefundRow(Long id, Long bookingId, long amountPaise, CurrencyCode currency, String reason, Refund.Status status, Long requestedBy, Refund.Source source, Long decidedBy, String providerRefundId,
                     Instant createdAt, Instant updatedAt) {
    }

    record OrderRow(Long id, String provider, String providerOrderId, String providerPaymentId, PaymentOrder.Status status, Instant createdAt) {
    }

    record ProviderEvent(String eventId, String providerOrderId, String providerPaymentId, String state, Long amountPaise, Instant receivedAt) {
    }

    record LedgerRow(String reference, Ledger.Account account, long amountPaise, Instant createdAt) {
    }

    record Details(PaymentRow payment, List<OrderRow> orders, List<ProviderEvent> events, List<RefundRow> refunds, List<LedgerRow> ledger) {
    }

    private static final String PAYMENTS = """
            select id, booking_id, rider_id, driver_id, reason, method, status, amount_paise, currency, discount_paise, commission_paise, refunded_paise, business_id, created_at, paid_at from payment""";
    private static final String REFUNDS = """
            select r.id, p.booking_id, r.amount_paise, p.currency, r.reason, r.status, r.requested_by, r.source, r.decided_by, r.provider_refund_id, r.created_at, r.updated_at
            from refund r join payment p on p.id = r.payment_id""";

    private final JdbcClient db;
    private final AuditLog audit;

    StaffPayments(JdbcClient db, AuditLog audit) {
        this.db = db;
        this.audit = audit;
    }

    PageOf<PaymentRow> search(PaymentFilter filter, TableRequest table) {
        return query(filter).page(db, table);
    }

    @Transactional
    public ResponseEntity<byte[]> export(Long staffId, PaymentFilter filter, TableRequest table) {
        audit.entry(staffId, "payment.export", "payments").save();
        return query(filter).csv(db, table, "payments");
    }

    private static TableQuery<PaymentRow> query(PaymentFilter filter) {
        return TableQuery.of(PaymentRow.class, PAYMENTS, "id")
                .where("booking_id = ? or exists (select 1 from payment_order o where o.payment_id = payment.id and ? in (o.provider_order_id, o.provider_payment_id))",
                        TableQuery.id(filter.q()), filter.q())
                .where("status = ?", filter.status()).where("method = ?", filter.method())
                .where("rider_id = ?", filter.riderId()).where("driver_id = ?", filter.driverId()).where("business_id = ?", filter.businessId())
                .where("created_at >= ?", utc(filter.from())).where("created_at < ?", utc(filter.to()))
                .sortable("bookingId", "booking_id").sortable("amountPaise", "amount_paise").sortable("createdAt", "created_at").sortable("paidAt", "paid_at");
    }

    private static LocalDateTime utc(Instant time) {
        return time == null ? null : LocalDateTime.ofInstant(time, ZoneOffset.UTC);
    }

    PageOf<RefundRow> refunds(Refund.Status status, TableRequest table) {
        return TableQuery.of(RefundRow.class, REFUNDS, "r.id").where("r.status = ?", status)
                .sortable("amountPaise", "r.amount_paise").sortable("createdAt", "r.created_at").page(db, table);
    }

    Details details(Long bookingId) {
        PaymentRow payment = db.sql(PAYMENTS + " where booking_id = ?").param(bookingId).query(TableQuery.rows(PaymentRow.class)).optional()
                .orElseThrow(() -> PaymentService.notFound(bookingId));
        return new Details(payment,
                rows(OrderRow.class, "select id, provider, provider_order_id, provider_payment_id, status, created_at from payment_order where payment_id = ? order by id", payment.id()),
                rows(ProviderEvent.class, """
                        select e.* from provider_event e join payment_order o on o.provider_order_id = e.provider_order_id
                        where o.payment_id = ? order by e.received_at""", payment.id()),
                rows(RefundRow.class, REFUNDS + " where r.payment_id = ? order by r.id", payment.id()),
                rows(LedgerRow.class, """
                        select t.reference, e.account, e.amount_paise, t.created_at from ledger_transaction t join ledger_entry e on e.transaction_id = t.id
                        where t.payment_id = ? order by e.id""", payment.id()));
    }

    private <T> List<T> rows(Class<T> type, String sql, Long paymentId) {
        return db.sql(sql).param(paymentId).query(TableQuery.rows(type)).list();
    }
}
