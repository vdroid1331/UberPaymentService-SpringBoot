package com.example.uberprojectpaymentservice;

import com.example.contracts.CurrencyCode;
import org.springframework.http.HttpHeaders;

import java.util.Optional;

/** The company that takes the money. Razorpay will be a second implementation of this. */
interface PaymentProvider {

    enum State {
        OPEN,
        PAID,
        FAILED
    }

    /** @param paymentId the provider's ID, empty until someone paid */
    record Result(String orderId, State state, String paymentId, long amountPaise, CurrencyCode currency) {
    }

    /** @param eventId the same when the provider repeats a webhook */
    record Webhook(String eventId, Result result) {
    }

    String name();

    String createOrder(long amountPaise, CurrencyCode currency);

    /** For orders whose webhook never arrived. */
    Result find(String orderId);

    /** Empty if the signature is wrong. Nothing in the body can be trusted before that check. */
    Optional<Webhook> verify(String body, HttpHeaders headers);

    /** Repeating it with the same key does not refund twice. */
    String refund(String paymentId, long amountPaise, String idempotencyKey);
}
