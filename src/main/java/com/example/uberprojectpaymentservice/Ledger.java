package com.example.uberprojectpaymentservice;

import com.example.contracts.CurrencyCode;
import com.example.contracts.PaymentMethod;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.List;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Double-entry bookkeeping. Money that arrives in an account is positive, money that leaves it or is owed to someone is negative,
 * and the entries of one transaction add up to zero. Each transaction has one currency. Entries are only added. The database refuses to change or delete them.
 */
@Component
class Ledger {

    enum Account {
        /** Money at the payment provider. */
        PROVIDER,
        /** Cash that drivers collected. */
        DRIVER_CASH,
        /** What drivers earned. */
        DRIVER,
        COMMISSION,
        /** Discounts, which the platform pays. */
        PROMOTION,
        /** What companies still owe. */
        BUSINESS,
        /** What companies transferred. */
        BANK
    }

    record Entry(Account account, Long driverId, long amountPaise) {
    }

    record Total(CurrencyCode currency, Account account, long amountPaise) {
    }

    /** @param payablePaise what the platform owes the driver. Negative if the driver owes commission for cash rides. */
    record Earnings(CurrencyCode currency, long earnedPaise, long cashCollectedPaise, long payablePaise, long payments) {
    }

    private final JdbcClient db;

    Ledger(JdbcClient db) {
        this.db = db;
    }

    void paid(Payment payment) {
        Entry received = switch (payment.getMethod()) {
            case CASH -> new Entry(Account.DRIVER_CASH, payment.getDriverId(), payment.getAmountPaise());
            case BUSINESS -> new Entry(Account.BUSINESS, null, payment.getAmountPaise());
            case ONLINE -> new Entry(Account.PROVIDER, null, payment.getAmountPaise());
        };
        add(payment.getId(), payment.getCurrency(), "payment-" + payment.getId(), received,
                new Entry(Account.PROMOTION, null, payment.getDiscountPaise()),
                new Entry(Account.DRIVER, payment.getDriverId(), payment.getCommissionPaise() - payment.getAmountPaise() - payment.getDiscountPaise()),
                new Entry(Account.COMMISSION, null, -payment.getCommissionPaise()));
    }

    /** Takes the money back from all sides in the same proportion. After a full refund nothing is left, whatever the steps were. */
    void refunded(Payment payment, Refund refund) {
        long before = payment.getRefundedPaise();
        long after = before + refund.getAmountPaise();
        long commission = share(payment, payment.getCommissionPaise(), after) - share(payment, payment.getCommissionPaise(), before);
        long discount = share(payment, payment.getDiscountPaise(), after) - share(payment, payment.getDiscountPaise(), before);
        add(payment.getId(), payment.getCurrency(), "refund-" + refund.getId(), new Entry(payment.getMethod() == PaymentMethod.BUSINESS ? Account.BUSINESS : Account.PROVIDER, null, -refund.getAmountPaise()),
                new Entry(Account.PROMOTION, null, -discount),
                new Entry(Account.DRIVER, payment.getDriverId(), refund.getAmountPaise() + discount - commission),
                new Entry(Account.COMMISSION, null, commission));
    }

    private static long share(Payment payment, long whole, long partPaise) {
        return (partPaise * whole + payment.getAmountPaise() / 2) / payment.getAmountPaise();
    }

    void invoicePaid(Long invoiceId, long totalPaise, CurrencyCode currency) {
        add(null, currency, "invoice-" + invoiceId, new Entry(Account.BANK, null, totalPaise), new Entry(Account.BUSINESS, null, -totalPaise));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    void add(Long paymentId, CurrencyCode currency, String reference, Entry... entries) {
        if (Stream.of(entries).mapToLong(Entry::amountPaise).sum() != 0) {
            throw new IllegalStateException("Unbalanced: " + reference);
        }
        db.sql("insert into ledger_transaction (payment_id, currency, reference, created_at) values (?, ?, ?, utc_timestamp(6))").params(paymentId, currency.name(), reference).update();
        long id = db.sql("select id from ledger_transaction where reference = ?").param(reference).query(Long.class).single();
        for (Entry entry : entries) {
            if (entry.amountPaise() == 0) {
                continue;
            }
            db.sql("insert into ledger_entry (transaction_id, account, driver_id, amount_paise) values (?, ?, ?, ?)")
                    .params(id, entry.account().name(), entry.driverId(), entry.amountPaise()).update();
        }
    }

    List<Earnings> earnings(Long driverId) {
        return db.sql("""
                select t.currency, -sum(if(e.account = 'DRIVER', e.amount_paise, 0)) as earned_paise,
                       sum(if(e.account = 'DRIVER_CASH', e.amount_paise, 0)) as cash_collected_paise,
                       -sum(e.amount_paise) as payable_paise, sum(e.account = 'DRIVER' and e.amount_paise < 0) as payments
                from ledger_entry e join ledger_transaction t on t.id = e.transaction_id where e.driver_id = ? group by t.currency order by t.currency desc""")
                .param(driverId).query(Earnings.class).list();
    }

    /** @param day where this currency is used */
    record Day(CurrencyCode currency, LocalDate day, long earnedPaise, long commissionPaise, long cashCollectedPaise, long payments) {

        Day plus(Day other) {
            return new Day(currency, day, earnedPaise + other.earnedPaise, commissionPaise + other.commissionPaise, cashCollectedPaise + other.cashCollectedPaise,
                    payments + other.payments);
        }
    }

    /** Days without payments are left out. Newest first. */
    List<Day> days(Long driverId, int days) {
        // The clock changes twice a year in London, so the days are made here and not in the database
        List<Day> transactions = db.sql("""
                select t.currency, t.created_at, t.reference like 'payment-%' as is_payment,
                       -sum(if(e.account = 'DRIVER', e.amount_paise, 0)) as earned, -sum(if(e.account = 'COMMISSION', e.amount_paise, 0)) as commission,
                       sum(if(e.account = 'DRIVER_CASH', e.amount_paise, 0)) as cash
                from payment p join ledger_transaction t on t.payment_id = p.id join ledger_entry e on e.transaction_id = t.id
                where p.driver_id = ? and t.created_at >= utc_timestamp() - interval ? day group by t.id""").params(driverId, days).query((row, n) -> {
            CurrencyCode currency = CurrencyCode.valueOf(row.getString("currency"));
            LocalDate day = row.getObject("created_at", LocalDateTime.class).atOffset(ZoneOffset.UTC).atZoneSameInstant(currency.zone()).toLocalDate();
            return new Day(currency, day, row.getLong("earned"), row.getLong("commission"), row.getLong("cash"), row.getLong("is_payment"));
        }).list();
        record Key(CurrencyCode currency, LocalDate day) {
        }
        return transactions.stream().collect(Collectors.toMap(day -> new Key(day.currency(), day.day()), Function.identity(), Day::plus)).values().stream()
                .sorted(Comparator.comparing(Day::day).reversed().thenComparing(Day::currency)).toList();
    }

    List<Total> totals() {
        return db.sql("""
                select t.currency, e.account, sum(e.amount_paise) as amount_paise from ledger_entry e join ledger_transaction t on t.id = e.transaction_id
                group by t.currency, e.account order by t.currency desc, e.account""").query(Total.class).list();
    }

    long unbalancedTransactions() {
        return db.sql("select count(*) from (select 1 from ledger_entry group by transaction_id having sum(amount_paise) <> 0) t").query(Long.class).single();
    }
}
