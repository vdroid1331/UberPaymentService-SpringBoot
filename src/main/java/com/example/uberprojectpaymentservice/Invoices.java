package com.example.uberprojectpaymentservice;

import com.example.contracts.BusinessChanged;
import com.example.contracts.CurrencyCode;
import com.example.contracts.PageOf;
import com.example.contracts.Topics;
import com.example.kafkasupport.AuditLog;
import com.example.websupport.Caller;
import com.example.websupport.TableQuery;
import com.example.websupport.TableRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * What companies owe, made from the ledger: every ride and refund on the account BUSINESS that is not on an invoice yet.
 * Running it again finds nothing new, so it does not matter how often it runs or when it was missed.
 */
@Service
@Transactional(isolation = Isolation.READ_COMMITTED)
public class Invoices {

    private static final ZoneId INDIA = ZoneId.of("Asia/Kolkata");

    public record Invoice(Long id, Long businessId, String name, String gstin, String billingAddress, long totalPaise, CurrencyCode currency, Instant createdAt, Instant paidAt, String paidNote) {
    }

    /** @param amountPaise negative for a refund */
    public record Line(Long bookingId, Long riderId, long amountPaise, Instant createdAt) {
    }

    public record InvoiceDetails(Invoice invoice, List<Line> lines) {
    }

    /** @param openPaise what will be on the next invoice */
    public record Account(long openPaise, CurrencyCode currency, List<Invoice> invoices) {
    }

    public record Filter(Long businessId, Boolean paid) {
    }

    /** What is not on an invoice yet. Payments of invoices have no payment_id, so they are left out. */
    private static final String OPEN = """
            from ledger_entry e join ledger_transaction t on t.id = e.transaction_id join payment p on p.id = t.payment_id
            left join invoice_line l on l.ledger_entry_id = e.id
            where e.account = 'BUSINESS' and l.invoice_id is null and p.business_id = ? and t.created_at < ?""";
    private static final String LINES = """
            select p.booking_id, p.rider_id, e.amount_paise, t.created_at from invoice_line l join ledger_entry e on e.id = l.ledger_entry_id
            join ledger_transaction t on t.id = e.transaction_id join payment p on p.id = t.payment_id""";
    private static final String INVOICE = "select id, business_id, name, gstin, billing_address, total_paise, currency, created_at, paid_at, paid_note from invoice";

    private final JdbcClient db;
    private final Ledger ledger;
    private final AuditLog audit;

    Invoices(JdbcClient db, Ledger ledger, AuditLog audit) {
        this.db = db;
        this.ledger = ledger;
        this.audit = audit;
    }

    @KafkaListener(topics = Topics.BUSINESS_CHANGED)
    public void onBusinessChanged(BusinessChanged event) {
        db.sql("insert ignore into business (id, name, gstin, billing_address, currency, revision) values (?, ?, ?, ?, ?, 0)")
                .params(event.businessId(), event.name(), event.gstin(), event.billingAddress(), event.currency().name()).update();
        // An older or repeated event changes nothing
        if (db.sql("update business set name = ?, gstin = ?, billing_address = ?, revision = ? where id = ? and revision < ?")
                .params(event.name(), event.gstin(), event.billingAddress(), event.revision(), event.businessId(), event.revision()).update() == 1) {
            db.sql("delete from business_admin where business_id = ?").param(event.businessId()).update();
            event.adminIds().forEach(id -> db.sql("insert into business_admin (business_id, rider_id) values (?, ?)").params(event.businessId(), id).update());
        }
    }

    /** Soon after a month ends in India, everything of that month goes on an invoice. */
    @Scheduled(initialDelay = 1, fixedDelay = 60, timeUnit = TimeUnit.MINUTES)
    public void closeMonth() {
        closeUntil(YearMonth.now(INDIA).atDay(1).atStartOfDay(INDIA).toInstant());
    }

    void closeUntil(Instant end) {
        db.sql("select id from business order by id").query(Long.class).list().forEach(id -> create(id, end));
    }

    /** Before the month is over, for a company that leaves for example. */
    public Invoice createNow(Long staffId, Long businessId) {
        Long id = create(businessId, Instant.now()).orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "This company owes nothing that is not on an invoice."));
        audit.entry(staffId, "invoice.create", "invoice:" + id).change("businessId", null, businessId).save();
        return find(id);
    }

    /** A company that only got refunds has them on a later invoice. */
    private Optional<Long> create(Long businessId, Instant end) {
        db.sql("select id from business where id = ? for update").param(businessId).query(Long.class).optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Company " + businessId + " not found"));
        LocalDateTime until = LocalDateTime.ofInstant(end, ZoneOffset.UTC);
        long total = db.sql("select coalesce(sum(e.amount_paise), 0) " + OPEN).params(businessId, until).query(Long.class).single();
        if (total <= 0) {
            return Optional.empty();
        }
        KeyHolder key = new GeneratedKeyHolder();
        db.sql("insert into invoice (business_id, name, gstin, billing_address, total_paise, currency, created_at) select id, name, gstin, billing_address, 0, currency, utc_timestamp(6) from business where id = ?")
                .param(businessId).update(key);
        Long id = key.getKey().longValue();
        db.sql("insert into invoice_line (ledger_entry_id, invoice_id) select e.id, " + id + " " + OPEN).params(businessId, until).update();
        // From the lines, because a ride may have ended in between
        db.sql("update invoice set total_paise = (select sum(e.amount_paise) from invoice_line l join ledger_entry e on e.id = l.ledger_entry_id where l.invoice_id = ?) where id = ?")
                .params(id, id).update();
        return Optional.of(id);
    }

    /** Someone in finance saw the money in the bank account. */
    public Invoice markPaid(Long staffId, Long id, String note) {
        if (db.sql("update invoice set paid_at = utc_timestamp(6), paid_note = ? where id = ? and paid_at is null").params(note, id).update() == 0) {
            find(id);
            throw new ResponseStatusException(HttpStatus.CONFLICT, "This invoice is already paid.");
        }
        Invoice invoice = find(id);
        ledger.invoicePaid(id, invoice.totalPaise(), invoice.currency());
        audit.entry(staffId, "invoice.paid", "invoice:" + id).change("paid", false, true).note(note).save();
        return invoice;
    }

    private Invoice find(Long id) {
        return db.sql(INVOICE + " where id = ?").param(id).query(TableQuery.rows(Invoice.class)).optional().orElseThrow(() -> notFound(id));
    }

    private static ResponseStatusException notFound(Long id) {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "Invoice " + id + " not found");
    }

    /** For admins of the company, and for staff who see payments. To others it does not exist. */
    @Transactional(readOnly = true)
    public InvoiceDetails details(Caller caller, Long id) {
        Invoice invoice = find(id);
        if (!caller.has("payment:view") && !(caller.has("ROLE_RIDER") && companyOf(caller.id()).filter(invoice.businessId()::equals).isPresent())) {
            throw notFound(id);
        }
        return new InvoiceDetails(invoice, db.sql(LINES + " where l.invoice_id = ? order by e.id").param(id).query(TableQuery.rows(Line.class)).list());
    }

    @Transactional(readOnly = true)
    public ResponseEntity<byte[]> export(Caller caller, Long id, TableRequest table) {
        details(caller, id);
        return TableQuery.of(Line.class, LINES, "e.id").where("l.invoice_id = ?", id).csv(db, table, "invoice-" + id);
    }

    /** A rider belongs to one company at most. */
    private Optional<Long> companyOf(Long riderId) {
        return db.sql("select max(business_id) from business_admin where rider_id = ? having max(business_id) is not null").param(riderId).query(Long.class).optional();
    }

    @Transactional(readOnly = true)
    public Account account(Long riderId) {
        Long businessId = companyOf(riderId).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "You are not an admin of a company."));
        return new Account(db.sql("select coalesce(sum(e.amount_paise), 0) " + OPEN).params(businessId, LocalDateTime.now(ZoneOffset.UTC).plusDays(1)).query(Long.class).single(),
                CurrencyCode.valueOf(db.sql("select currency from business where id = ?").param(businessId).query(String.class).single()),
                db.sql(INVOICE + " where business_id = ? order by id desc limit 100").param(businessId).query(TableQuery.rows(Invoice.class)).list());
    }

    @Transactional(readOnly = true)
    public PageOf<Invoice> search(Filter filter, TableRequest table) {
        return TableQuery.of(Invoice.class, INVOICE, "id").where("business_id = ?", filter.businessId()).where("(paid_at is not null) = ?", filter.paid())
                .sortable("id", "id").sortable("name", "name").sortable("totalPaise", "total_paise").sortable("createdAt", "created_at").page(db, table);
    }
}
