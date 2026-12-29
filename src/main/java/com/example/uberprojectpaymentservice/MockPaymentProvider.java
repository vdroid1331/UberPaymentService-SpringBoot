package com.example.uberprojectpaymentservice;

import com.example.contracts.CurrencyCode;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;

/**
 * Pretends to be a payment company. Works like Razorpay: an order, a checkout, then a signed webhook.
 * No real money and no card details. Does not exist in the "production" profile.
 */
@Component
@Profile("!production")
class MockPaymentProvider implements PaymentProvider {

    static final String SIGNATURE = "X-Mock-Signature";

    /** What the person testing chooses in the checkout. */
    enum Outcome {
        SUCCEED,
        FAIL,
        /** Nothing is paid and no webhook is sent. */
        TIME_OUT,
        /** It is paid, but the webhook gets lost. */
        LOSE_WEBHOOK
    }

    private record Body(String eventId, String event, String orderId, String paymentId, long amountPaise, CurrencyCode currency) {
    }

    private record Row(String id, long amountPaise, CurrencyCode currency, String state, String paymentId) {
    }

    private static final Logger log = LoggerFactory.getLogger(MockPaymentProvider.class);

    private final JdbcClient db;
    private final JsonMapper json;
    private final Environment environment;
    private final byte[] secret;
    private final RestClient http = RestClient.create();

    MockPaymentProvider(JdbcClient db, JsonMapper json, Environment environment, PaymentSettings settings) {
        this.db = db;
        this.json = json;
        this.environment = environment;
        this.secret = settings.webhookSecret().getBytes(StandardCharsets.UTF_8);
    }

    @Override
    public String name() {
        return "mock";
    }

    @Override
    public String createOrder(long amountPaise, CurrencyCode currency) {
        String id = newId("order");
        db.sql("insert into mock_order (id, amount_paise, currency, state) values (?, ?, ?, 'OPEN')").params(id, amountPaise, currency.name()).update();
        return id;
    }

    @Override
    public Result find(String orderId) {
        Row row = db.sql("select * from mock_order where id = ?").param(orderId).query(Row.class).single();
        return new Result(row.id(), State.valueOf(row.state()), row.paymentId(), row.amountPaise(), row.currency());
    }

    /** Returns false if the order was already paid or failed. */
    boolean checkout(String orderId, Outcome outcome) {
        if (outcome == Outcome.TIME_OUT) {
            return find(orderId).state() == State.OPEN;
        }
        State state = outcome == Outcome.FAIL ? State.FAILED : State.PAID;
        if (db.sql("update mock_order set state = ?, payment_id = ? where id = ? and state = 'OPEN'").params(state.name(), newId("pay"), orderId).update() == 0) {
            return false;
        }
        if (outcome != Outcome.LOSE_WEBHOOK) {
            Result result = find(orderId);
            String body = json.writeValueAsString(new Body(newId("evt"), state == State.PAID ? "payment.captured" : "payment.failed",
                    orderId, result.paymentId(), result.amountPaise(), result.currency()));
            Thread.startVirtualThread(() -> send(body));
        }
        return true;
    }

    /** Over HTTP, so the whole path is the same as with a real provider. */
    private void send(String body) {
        String url = "http://localhost:" + environment.getProperty("local.server.port") + "/webhooks/mock";
        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                http.post().uri(url).contentType(MediaType.APPLICATION_JSON).header(SIGNATURE, sign(body)).body(body).retrieve().toBodilessEntity();
                return;
            } catch (RestClientException ex) {
                log.warn("Webhook attempt {} failed: {}", attempt, ex.toString());
            }
        }
    }

    @Override
    public Optional<Webhook> verify(String body, HttpHeaders headers) {
        String signature = headers.getFirst(SIGNATURE);
        // Takes the same time whether the first or the last character is wrong
        if (signature == null || !MessageDigest.isEqual(sign(body).getBytes(StandardCharsets.UTF_8), signature.getBytes(StandardCharsets.UTF_8))) {
            return Optional.empty();
        }
        Body event = json.readValue(body, Body.class);
        State state = switch (event.event()) {
            case "payment.captured" -> State.PAID;
            case "payment.failed" -> State.FAILED;
            default -> State.OPEN;
        };
        return Optional.of(new Webhook(event.eventId(), new Result(event.orderId(), state, event.paymentId(), event.amountPaise(), event.currency())));
    }

    @Override
    public String refund(String paymentId, long amountPaise, String idempotencyKey) {
        db.sql("insert ignore into mock_refund (idempotency_key, id, payment_id, amount_paise) values (?, ?, ?, ?)")
                .params(idempotencyKey, newId("rfnd"), paymentId, amountPaise).update();
        return db.sql("select id from mock_refund where idempotency_key = ?").param(idempotencyKey).query(String.class).single();
    }

    String sign(String body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(body.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static String newId(String type) {
        return type + "_mock_" + UUID.randomUUID().toString().replace("-", "");
    }
}
