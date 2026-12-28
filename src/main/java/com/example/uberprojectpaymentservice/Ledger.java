package com.example.uberprojectpaymentservice;

import com.example.contracts.PaymentMethod;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.List;
import java.util.stream.Stream;

/**
 * Double-entry bookkeeping. Money that arrives in an account is positive, money that leaves it or is owed to someone is negative,
 * and the entries of one transaction add up to zero. Entries are only added. The database refuses to change or delete them.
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
        COMMISSION
    }

    record Entry(Account account, Long driverId, long amountPaise) {
    }

    record Total(Account account, long amountPaise) {
    }

    /** @param payablePaise what the platform owes the driver. Negative if the driver owes commission for cash rides. */
    record Earnings(long earnedPaise, long cashCollectedPaise, long payablePaise, long payments) {
    }

    private final JdbcClient db;

    Ledger(JdbcClient db) {
        this.db = db;
    }

    void paid(Payment payment) {
        Entry received = payment.getMethod() == PaymentMethod.CASH ? new Entry(Account.DRIVER_CASH, payment.getDriverId(), payment.getAmountPaise())
                : new Entry(Account.PROVIDER, null, payment.getAmountPaise());
        add(payment, "payment-" + payment.getId(), received,
                new Entry(Account.DRIVER, payment.getDriverId(), payment.getCommissionPaise() - payment.getAmountPaise()),
                new Entry(Account.COMMISSION, null, -payment.getCommissionPaise()));
    }

    /** Takes the money back from both sides in the same proportion. After a full refund nothing is left, whatever the steps were. */
    void refunded(Payment payment, Refund refund) {
        long before = payment.getRefundedPaise();
        long commission = commissionOf(payment, before + refund.getAmountPaise()) - commissionOf(payment, before);
        add(payment, "refund-" + refund.getId(), new Entry(Account.PROVIDER, null, -refund.getAmountPaise()),
                new Entry(Account.DRIVER, payment.getDriverId(), refund.getAmountPaise() - commission),
                new Entry(Account.COMMISSION, null, commission));
    }

    private static long commissionOf(Payment payment, long partPaise) {
        return (partPaise * payment.getCommissionPaise() + payment.getAmountPaise() / 2) / payment.getAmountPaise();
    }

    @Transactional(propagation = Propagation.MANDATORY)
    void add(Payment payment, String reference, Entry... entries) {
        if (Stream.of(entries).mapToLong(Entry::amountPaise).sum() != 0) {
            throw new IllegalStateException("Unbalanced: " + reference);
        }
        db.sql("insert into ledger_transaction (payment_id, reference, created_at) values (?, ?, utc_timestamp(6))").params(payment.getId(), reference).update();
        long id = db.sql("select id from ledger_transaction where reference = ?").param(reference).query(Long.class).single();
        for (Entry entry : entries) {
            db.sql("insert into ledger_entry (transaction_id, account, driver_id, amount_paise) values (?, ?, ?, ?)")
                    .params(id, entry.account().name(), entry.driverId(), entry.amountPaise()).update();
        }
    }

    Earnings earnings(Long driverId) {
        return db.sql("""
                select coalesce(-sum(if(account = 'DRIVER', amount_paise, 0)), 0) as earned_paise,
                       coalesce(sum(if(account = 'DRIVER_CASH', amount_paise, 0)), 0) as cash_collected_paise,
                       coalesce(-sum(amount_paise), 0) as payable_paise,
                       coalesce(sum(account = 'DRIVER' and amount_paise < 0), 0) as payments
                from ledger_entry where driver_id = ?""").param(driverId).query(Earnings.class).single();
    }

    /** @param day in India */
    record Day(LocalDate day, long earnedPaise, long commissionPaise, long cashCollectedPaise, long payments) {
    }

    /** Days without payments are left out. Newest first. */
    List<Day> days(Long driverId, int days) {
        return db.sql("""
                select date(t.created_at + interval 330 minute) as day,
                       -sum(if(e.account = 'DRIVER', e.amount_paise, 0)) as earned_paise,
                       -sum(if(e.account = 'COMMISSION', e.amount_paise, 0)) as commission_paise,
                       sum(if(e.account = 'DRIVER_CASH', e.amount_paise, 0)) as cash_collected_paise,
                       count(distinct if(t.reference like 'payment-%', t.id, null)) as payments
                from payment p join ledger_transaction t on t.payment_id = p.id join ledger_entry e on e.transaction_id = t.id
                where p.driver_id = ? and t.created_at >= utc_timestamp() - interval ? day
                group by day order by day desc""").params(driverId, days).query(Day.class).list();
    }

    List<Total> totals() {
        return db.sql("select account, sum(amount_paise) as amount_paise from ledger_entry group by account order by account").query(Total.class).list();
    }

    long unbalancedTransactions() {
        return db.sql("select count(*) from (select 1 from ledger_entry group by transaction_id having sum(amount_paise) <> 0) t").query(Long.class).single();
    }
}
