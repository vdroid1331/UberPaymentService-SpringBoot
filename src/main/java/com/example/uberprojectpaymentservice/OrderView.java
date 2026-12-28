package com.example.uberprojectpaymentservice;

/** {@code provider} tells the app which checkout to show. "mock" is a test: no real money and no card details. */
public record OrderView(String orderId, String provider, String status, long amountPaise) {
}
