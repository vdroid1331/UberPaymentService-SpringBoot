package com.example.uberprojectpaymentservice;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;

/** Finishes what a lost webhook, a crash or a provider outage left open. Each step is safe to repeat. */
@Component
class PaymentChecks {

    private static final Logger log = LoggerFactory.getLogger(PaymentChecks.class);

    private final PaymentOrderRepository orders;
    private final RefundRepository refunds;
    private final PaymentProvider provider;
    private final PaymentService payments;
    private final RefundService refundService;
    private final PaymentSettings settings;

    PaymentChecks(PaymentOrderRepository orders, RefundRepository refunds, PaymentProvider provider, PaymentService payments, RefundService refundService,
                  PaymentSettings settings) {
        this.orders = orders;
        this.refunds = refunds;
        this.provider = provider;
        this.payments = payments;
        this.refundService = refundService;
        this.settings = settings;
    }

    @Scheduled(fixedDelayString = "${payments.check-every:15s}")
    void run() {
        Instant now = Instant.now();
        orders.findTop100ByStatusAndCreatedAtBeforeOrderById(PaymentOrder.Status.OPEN, now.minus(settings.checkAfter())).forEach(order -> attempt(() -> {
            PaymentProvider.Result result = provider.find(order.getProviderOrderId());
            if (result.state() != PaymentProvider.State.OPEN) {
                payments.settle(result);
            } else if (order.getCreatedAt().isBefore(now.minus(settings.expireAfter()))) {
                payments.expire(order);
            }
        }));
        orders.findTop100ByStatusAndCreatedAtBeforeOrderById(PaymentOrder.Status.PAID_TWICE, now).forEach(order -> attempt(() -> refundService.giveBack(order)));
        refunds.findTop100ByStatusOrderById(Refund.Status.APPROVED).forEach(refund -> attempt(() -> refundService.send(refund.getId())));
    }

    private static void attempt(Runnable step) {
        try {
            step.run();
        } catch (RuntimeException ex) {
            log.warn("Trying again later: {}", ex.toString());
        }
    }
}
