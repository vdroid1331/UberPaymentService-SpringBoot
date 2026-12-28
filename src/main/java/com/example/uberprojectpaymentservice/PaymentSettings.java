package com.example.uberprojectpaymentservice;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/** {@code commission} is in basis points: 2000 is 20 %. */
@ConfigurationProperties("payments")
record PaymentSettings(int commission, Duration checkAfter, Duration expireAfter, String webhookSecret) {

    long commissionOf(long amountPaise) {
        return (amountPaise * commission + 5000) / 10_000;
    }
}
