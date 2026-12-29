package com.example.uberprojectpaymentservice;

import com.example.contracts.BusinessChanged;
import com.example.contracts.CurrencyCode;
import com.example.contracts.Flag;
import com.example.contracts.PaymentMethod;
import com.example.contracts.PaymentReason;
import com.example.contracts.PaymentRequested;
import com.example.contracts.PaymentStatus;
import com.example.contracts.PaymentStatusChanged;
import com.example.contracts.Topics;
import com.example.kafkasupport.EventSender;
import com.example.websupport.Flags;
import com.jayway.jsonpath.JsonPath;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Profile;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.mysql.MySQLContainer;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doReturn;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;

/** Uses a real MySQL and Kafka, and real HTTP for the webhooks. After every test the books must balance. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
class PaymentApiTest {

    private static final long FARE = 36_601;
    private static final AtomicLong IDS = new AtomicLong(1);
    private static final RequestPostProcessor SUPPORT = as("900", "support:handle");
    private static final RequestPostProcessor FINANCE = as("901", "refund:approve", "payment:view", "SECOND_FACTOR");

    @TestConfiguration(proxyBeanMethods = false)
    static class Containers {

        final List<PaymentStatusChanged> sent = new CopyOnWriteArrayList<>();

        @Bean
        @ServiceConnection
        static MySQLContainer mysql() {
            return new MySQLContainer("mysql:9.7").withCommand("--log-bin-trust-function-creators=1"); // for the triggers, without root
        }

        @Bean
        @ServiceConnection
        static KafkaContainer kafka() {
            return new KafkaContainer("apache/kafka:4.4.0");
        }

        @KafkaListener(topics = Topics.PAYMENT_STATUS, groupId = "test")
        void onStatus(PaymentStatusChanged event) {
            sent.add(event);
        }
    }

    @MockitoSpyBean
    private Flags flags;
    @Autowired
    private MockMvcTester mvc;
    @Autowired
    private Containers containers;
    @Autowired
    private EventSender kafka;
    @Autowired
    private MockPaymentProvider provider;
    @Autowired
    private PaymentChecks checks;
    @Autowired
    private Ledger ledger;
    @Autowired
    private Invoices invoices;
    @Autowired
    private JdbcClient db;
    @Autowired
    private JsonMapper json;

    private final long booking = IDS.incrementAndGet();
    private final long rider = 10_000 + booking;
    private final long driver = 20_000 + booking;

    private static RequestPostProcessor as(String subject, String... authorities) {
        return jwt().jwt(token -> token.subject(subject)).authorities(AuthorityUtils.createAuthorityList(authorities));
    }

    private RequestPostProcessor rider() {
        return as(String.valueOf(rider), "ROLE_RIDER");
    }

    private RequestPostProcessor driver() {
        return as(String.valueOf(driver), "ROLE_DRIVER");
    }

    private void rideEnded(PaymentMethod method) {
        PaymentRequested event = PaymentRequested.of(booking, rider, driver, FARE, method, PaymentReason.RIDE, 0, null, CurrencyCode.INR);
        kafka.send(event);
        kafka.send(event);
        awaitStatus(PaymentStatus.PENDING);
    }

    private String status() {
        return db.sql("select status from payment where booking_id = ?").param(booking).query(String.class).optional().orElse("");
    }

    private void awaitStatus(PaymentStatus status) {
        Awaitility.await().atMost(Duration.ofSeconds(20)).pollInterval(Duration.ofMillis(50)).until(() -> status().equals(status.name()));
    }

    private MvcTestResult post(RequestPostProcessor who, String path, String key, String body) {
        return mvc.post().uri("/api/v1/payments" + path).with(who).header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON).content(body).exchange();
    }

    private String pay(String key) throws Exception {
        MvcTestResult result = post(rider(), "/bookings/" + booking + "/orders", key, "{\"amountPaise\":1}");
        assertThat(result).hasStatusOk().bodyJson().extractingPath("$.amountPaise").isEqualTo((int) FARE); // not 1, from the body
        return JsonPath.read(result.getResponse().getContentAsString(), "$.orderId");
    }

    private MvcTestResult checkout(String order, MockPaymentProvider.Outcome outcome) {
        return post(rider(), "/mock-checkout/" + order, "", "{\"outcome\":\"" + outcome + "\"}");
    }

    private void paidOnline() throws Exception {
        rideEnded(PaymentMethod.ONLINE);
        assertThat(checkout(pay("a"), MockPaymentProvider.Outcome.SUCCEED)).hasStatus(202);
        awaitStatus(PaymentStatus.PAID);
    }

    private String webhook(String event, String order, long amount) {
        return json.writeValueAsString(Map.of("eventId", "evt-" + IDS.incrementAndGet(), "event", event, "orderId", order, "paymentId", "pay-" + order, "amountPaise", amount, "currency", "INR"));
    }

    private MvcTestResult receive(String body, String signature) {
        return mvc.post().uri("/webhooks/mock").contentType(MediaType.APPLICATION_JSON).header(MockPaymentProvider.SIGNATURE, signature).content(body).exchange();
    }

    private long account(String account) {
        return db.sql("select coalesce(sum(e.amount_paise), 0) from ledger_entry e join ledger_transaction t on t.id = e.transaction_id join payment p on p.id = t.payment_id where p.booking_id = ? and e.account = ?")
                .params(booking, account).query(Long.class).single();
    }

    private long ledgerTransactions() {
        return db.sql("select count(*) from ledger_transaction t join payment p on p.id = t.payment_id where p.booking_id = ?").param(booking).query(Long.class).single();
    }

    @AfterEach
    void theBooksBalance() {
        assertThat(ledger.unbalancedTransactions()).isZero();
        assertThat(ledger.totals().stream().mapToLong(Ledger.Total::amountPaise).sum()).isZero();
    }

    @Test
    void aPaidRideIsSharedBetweenDriverAndPlatform() throws Exception {
        paidOnline();
        assertThat(account("PROVIDER")).isEqualTo(FARE);
        assertThat(account("COMMISSION")).isEqualTo(-7320);
        assertThat(account("DRIVER")).isEqualTo(-29_281);
        assertThat(mvc.get().uri("/api/v1/payments/earnings").with(driver())).hasStatusOk().bodyJson()
                .isLenientlyEqualTo("[{\"earnedPaise\":29281,\"cashCollectedPaise\":0,\"payablePaise\":29281,\"payments\":1}]");
        assertThat(mvc.get().uri("/api/v1/payments/earnings/days").with(driver())).hasStatusOk().bodyJson().isLenientlyEqualTo("[{\"day\":\""
                + LocalDate.now(ZoneId.of("Asia/Kolkata")) + "\",\"earnedPaise\":29281,\"commissionPaise\":7320,\"cashCollectedPaise\":0,\"payments\":1}]");
        Awaitility.await().until(() -> containers.sent.stream().filter(e -> e.bookingId() == booking).map(PaymentStatusChanged::status).toList()
                .equals(List.of(PaymentStatus.PENDING, PaymentStatus.PAID)));
        assertThat(post(rider(), "/bookings/" + booking + "/orders", "b", "{}")).hasStatus(409);
    }

    @Test
    void aDoubleTapCreatesOneOrder() throws Exception {
        rideEnded(PaymentMethod.ONLINE);
        try (var pool = Executors.newFixedThreadPool(8)) {
            List<Callable<String>> taps = IntStream.range(0, 8).<Callable<String>>mapToObj(i -> () -> pay("key-" + i % 2)).toList();
            assertThat(pool.invokeAll(taps).stream().map(f -> f.resultNow()).distinct()).hasSize(1);
            String order = pay("key-0");
            List<Callable<Integer>> payments = IntStream.range(0, 4).<Callable<Integer>>mapToObj(i -> () -> checkout(order, MockPaymentProvider.Outcome.SUCCEED).getResponse().getStatus()).toList();
            assertThat(pool.invokeAll(payments).stream().map(f -> f.resultNow())).containsOnlyOnce(202);
        }
        awaitStatus(PaymentStatus.PAID);
        assertThat(ledgerTransactions()).isEqualTo(1);
    }

    @Test
    void aRepeatedWebhookCountsOnce() throws Exception {
        rideEnded(PaymentMethod.ONLINE);
        String body = webhook("payment.captured", pay("a"), FARE);
        try (var pool = Executors.newFixedThreadPool(6)) {
            List<Callable<Integer>> repeats = IntStream.range(0, 6).<Callable<Integer>>mapToObj(i -> () -> receive(body, provider.sign(body)).getResponse().getStatus()).toList();
            assertThat(pool.invokeAll(repeats).stream().map(f -> f.resultNow())).containsOnly(204);
        }
        assertThat(status()).isEqualTo("PAID");
        assertThat(ledgerTransactions()).isEqualTo(1);
    }

    @Test
    void aForgedWebhookChangesNothing() throws Exception {
        rideEnded(PaymentMethod.ONLINE);
        String order = pay("a");
        String body = webhook("payment.captured", order, FARE);
        assertThat(receive(body, "0".repeat(64))).hasStatus(401);
        assertThat(mvc.post().uri("/webhooks/mock").contentType(MediaType.APPLICATION_JSON).content(body)).hasStatus(401);
        String other = webhook("payment.captured", "order_other", FARE);
        assertThat(receive(body, provider.sign(other))).hasStatus(401); // a real signature of another message
        String cheap = webhook("payment.captured", order, 1);
        assertThat(receive(cheap, provider.sign(cheap))).hasStatus(204); // signed, but the amount is wrong
        String pounds = body.replace("INR", "GBP").replace("evt-", "evt-gbp-");
        assertThat(receive(pounds, provider.sign(pounds))).hasStatus(204); // or the currency
        assertThat(status()).isEqualTo("PENDING");
        assertThat(ledgerTransactions()).isZero();
    }

    @Test
    void aLateWebhookStillCountsAndASecondPaymentIsReturned() throws Exception {
        rideEnded(PaymentMethod.ONLINE);
        String first = pay("a");
        db.sql("update payment_order set created_at = utc_timestamp(6) - interval 1 hour where provider_order_id = ?").param(first).update();
        checks.run();
        assertThat(status()).isEqualTo("FAILED"); // gave up waiting
        String second = pay("b");
        assertThat(second).isNotEqualTo(first);
        String late = webhook("payment.captured", first, FARE);
        assertThat(receive(late, provider.sign(late))).hasStatus(204);
        assertThat(status()).isEqualTo("PAID");
        String twice = webhook("payment.captured", second, FARE);
        assertThat(receive(twice, provider.sign(twice))).hasStatus(204);
        checks.run();
        checks.run();
        assertThat(ledgerTransactions()).isEqualTo(1);
        assertThat(db.sql("select amount_paise from mock_refund where payment_id = ?").param("pay-" + second).query(Long.class).list()).containsExactly(FARE);
        String failure = webhook("payment.failed", first, FARE);
        receive(failure, provider.sign(failure));
        assertThat(status()).isEqualTo("PAID");
    }

    @Test
    void aFailedPaymentCanBeRepeated() throws Exception {
        rideEnded(PaymentMethod.ONLINE);
        String first = pay("a");
        checkout(first, MockPaymentProvider.Outcome.FAIL);
        awaitStatus(PaymentStatus.FAILED);
        assertThat(checkout(first, MockPaymentProvider.Outcome.SUCCEED)).hasStatus(409);
        checkout(pay("b"), MockPaymentProvider.Outcome.SUCCEED);
        awaitStatus(PaymentStatus.PAID);
    }

    @Test
    void aLostWebhookIsFoundByAsking() throws Exception {
        rideEnded(PaymentMethod.ONLINE);
        checkout(pay("a"), MockPaymentProvider.Outcome.LOSE_WEBHOOK);
        assertThat(status()).isEqualTo("PENDING");
        checks.run();
        assertThat(status()).isEqualTo("PAID");
    }

    @Test
    void theDriverConfirmsCashOnce() {
        rideEnded(PaymentMethod.CASH);
        String path = "/bookings/" + booking + "/cash";
        assertThat(post(as("5", "ROLE_DRIVER"), path, "", "")).hasStatus(404);
        assertThat(post(rider(), path, "", "")).hasStatus(403);
        assertThat(post(driver(), path, "", "")).hasStatusOk();
        assertThat(post(driver(), path, "", "")).hasStatusOk();
        assertThat(ledgerTransactions()).isEqualTo(1);
        assertThat(mvc.get().uri("/api/v1/payments/earnings").with(driver())).bodyJson() // the driver kept the fare and owes the commission
                .isLenientlyEqualTo("[{\"earnedPaise\":29281,\"cashCollectedPaise\":36601,\"payablePaise\":-7320}]");
        assertThat(refund(100, "a")).hasStatus(422);
    }

    @Test
    void aRiderCanPayACashRideOnlineInstead() throws Exception {
        rideEnded(PaymentMethod.CASH);
        checkout(pay("a"), MockPaymentProvider.Outcome.SUCCEED);
        awaitStatus(PaymentStatus.PAID);
        assertThat(post(driver(), "/bookings/" + booking + "/cash", "", "")).hasStatus(409);
        assertThat(account("DRIVER_CASH")).isZero();
    }

    private MvcTestResult refund(long amount, String key) {
        return post(SUPPORT, "/bookings/" + booking + "/refunds", key, "{\"amountPaise\":" + amount + ",\"reason\":\"Wrong route\"}");
    }

    private Integer refundId(long amount, String key) throws Exception {
        MvcTestResult result = refund(amount, key);
        assertThat(result).hasStatus(201);
        return JsonPath.read(result.getResponse().getContentAsString(), "$.id");
    }

    @Test
    void refundsNeedApprovalAndNeverExceedThePayment() throws Exception {
        rideEnded(PaymentMethod.ONLINE);
        assertThat(refund(100, "early")).hasStatus(409);
        checkout(pay("a"), MockPaymentProvider.Outcome.SUCCEED);
        awaitStatus(PaymentStatus.PAID);

        Integer first = refundId(10_001, "r1");
        assertThat(refundId(10_001, "r1")).isEqualTo(first);
        assertThat(account("PROVIDER")).isEqualTo(FARE); // only asked for so far
        assertThat(post(SUPPORT, "/refunds/" + first + "/approve", "", "")).hasStatus(403);
        assertThat(refund(FARE - 10_000, "r2")).hasStatus(422);
        try (var pool = Executors.newFixedThreadPool(4)) {
            List<Callable<Integer>> clicks = IntStream.range(0, 4).<Callable<Integer>>mapToObj(i -> () -> post(FINANCE, "/refunds/" + first + "/approve", "", "").getResponse().getStatus()).toList();
            assertThat(pool.invokeAll(clicks).stream().map(f -> f.resultNow())).containsOnly(200);
        }
        assertThat(status()).isEqualTo("PARTIALLY_REFUNDED");
        assertThat(ledgerTransactions()).isEqualTo(2);
        assertThat(post(FINANCE, "/refunds/" + first + "/reject", "", "")).hasStatus(409);

        Integer rejected = refundId(FARE - 10_001, "r3");
        assertThat(post(FINANCE, "/refunds/" + rejected + "/reject", "", "")).hasStatusOk();
        Integer rest = refundId(FARE - 10_001, "r4");
        assertThat(post(FINANCE, "/refunds/" + rest + "/approve", "", "")).hasStatusOk().bodyJson().extractingPath("$.status").isEqualTo("DONE");
        assertThat(status()).isEqualTo("REFUNDED");
        for (String account : List.of("PROVIDER", "DRIVER", "COMMISSION")) {
            assertThat(account(account)).as(account).isZero();
        }
        assertThat(refund(1, "r5")).hasStatus(422);
    }

    @Test
    void ledgerEntriesCannotBeChanged() throws Exception {
        paidOnline();
        assertThatThrownBy(() -> db.sql("update ledger_entry set amount_paise = 0").update()).hasMessageContaining("never changed");
        assertThatThrownBy(() -> db.sql("delete from ledger_entry").update()).hasMessageContaining("never deleted");
    }

    @Test
    void everyoneSeesOnlyTheirOwnPayments() throws Exception {
        paidOnline();
        String path = "/api/v1/payments/bookings/" + booking;
        assertThat(mvc.get().uri(path).with(rider())).hasStatusOk();
        assertThat(mvc.get().uri(path).with(driver())).hasStatusOk();
        assertThat(mvc.get().uri(path).with(FINANCE)).hasStatusOk();
        assertThat(mvc.get().uri(path).with(SUPPORT)).hasStatus(403);
        assertThat(mvc.get().uri(path).with(as("5", "ROLE_RIDER"))).hasStatus(404);
        assertThat(mvc.get().uri(path)).hasStatus(401);
        assertThat(post(as("5", "ROLE_RIDER"), "/bookings/" + booking + "/orders", "x", "")).hasStatus(404);
        assertThat(mvc.get().uri("/api/v1/payments").with(rider())).bodyJson().extractingPath("$.items.length()").isEqualTo(1);
        assertThat(mvc.get().uri("/api/v1/payments/ledger").with(rider())).hasStatus(403);
        assertThat(mvc.get().uri("/api/v1/payments/ledger").with(FINANCE)).bodyJson().extractingPath("$.balanced").isEqualTo(true);
    }

    @Test
    void theMockIsNotInProduction() {
        for (Class<?> type : List.of(MockPaymentProvider.class, MockCheckoutController.class)) {
            assertThat(type.getAnnotation(Profile.class).value()).containsExactly("!production");
        }
    }

    @Test
    void staffSeeEverythingAboutAPaymentAndChangeNothing() throws Exception {
        paidOnline();
        Integer refund = refundId(1_000, "d1");
        post(FINANCE, "/refunds/" + refund + "/approve", "", "");
        assertThat(mvc.get().uri("/api/v1/payments/bookings/" + booking + "/details").with(FINANCE)).hasStatusOk().bodyJson().isLenientlyEqualTo("""
                {"payment":{"status":"PARTIALLY_REFUNDED","refundedPaise":1000},"orders":[{"status":"PAID"}],"events":[{"state":"PAID","amountPaise":%d}],
                 "refunds":[{"bookingId":%d,"status":"DONE"}]}""".formatted(FARE, booking));
        assertThat(mvc.get().uri("/api/v1/payments/search").param("q", "#" + booking).with(FINANCE)).bodyJson().isLenientlyEqualTo("{\"items\":[{\"bookingId\":" + booking + "}],\"more\":false}");
        assertThat(mvc.get().uri("/api/v1/payments/search?status=PENDING").param("q", "#" + booking).with(FINANCE)).bodyJson().extractingPath("$.items.length()").isEqualTo(0);
        assertThat(mvc.get().uri("/api/v1/payments/refunds?sort=-createdAt&size=1").with(FINANCE)).bodyJson().extractingPath("$.items[0].bookingId").isEqualTo((int) booking);
        for (String path : List.of("/bookings/" + booking + "/details", "/search", "/export", "/refunds")) {
            assertThat(mvc.get().uri("/api/v1/payments" + path).with(rider())).as(path).hasStatus(403);
        }
        assertThat(mvc.get().uri("/api/v1/payments/export").with(as("900", "payment:view"))).hasStatus(403);
        assertThat(mvc.get().uri("/api/v1/payments/export").with(FINANCE)).hasStatusOk().bodyText().contains("commissionPaise");
        assertThat(db.sql("select payload from outbox where topic = 'admin.action' and event_key = ? order by id").param("refund:" + refund).query(String.class).list())
                .hasSize(2).last().asString().contains("refund.approve", "\"after\":\"APPROVED\"");
    }

    @Test
    void aRefundNeedsAFreshCodeAndMaybeASecondPerson() throws Exception {
        paidOnline();
        Integer refund = refundId(1_000, "t1");
        assertThat(post(as("900", "refund:approve"), "/refunds/" + refund + "/approve", "", "")).hasStatus(403).bodyJson().extractingPath("$.code").isEqualTo("SECOND_FACTOR_NEEDED");
        doReturn(true).when(flags).isOn(Flag.REFUND_BY_TWO_PEOPLE);
        Long asked = db.sql("select requested_by from refund where id = ?").param(refund).query(Long.class).single();
        assertThat(post(as(asked.toString(), "refund:approve", "SECOND_FACTOR"), "/refunds/" + refund + "/approve", "", "")).hasStatus(403);
        assertThat(post(as("999", "refund:approve", "SECOND_FACTOR"), "/refunds/" + refund + "/approve", "", "")).hasStatusOk();
    }

    private MvcTestResult askInTheChat(RequestPostProcessor who, long riderId, String amount) {
        return mvc.post().uri("/internal/bookings/" + booking + "/refund-requests").with(who).contentType(MediaType.APPLICATION_JSON)
                .content("{\"riderId\":" + riderId + ",\"amountPaise\":" + amount + ",\"reason\":\"Wrong route\"}").exchange();
    }

    @Test
    void aRiderCanOnlyAskForARefundAndOnlyOncePerRide() throws Exception {
        RequestPostProcessor service = as("service:support", "ROLE_SERVICE");
        rideEnded(PaymentMethod.ONLINE);
        long riderId = db.sql("select rider_id from payment where booking_id = ?").param(booking).query(Long.class).single();
        assertThat(askInTheChat(service, riderId, "null")).hasStatus(409); // not paid yet
        checkout(pay("a"), MockPaymentProvider.Outcome.SUCCEED);
        awaitStatus(PaymentStatus.PAID);
        assertThat(askInTheChat(service, riderId + 100_000, "null")).hasStatus(404); // someone else's ride
        assertThat(askInTheChat(service, riderId, "" + (FARE + 1))).hasStatus(422);
        assertThat(askInTheChat(service, riderId, "null")).hasStatusOk().bodyJson().isLenientlyEqualTo("{\"amountPaise\":" + FARE + ",\"status\":\"REQUESTED\"}");
        assertThat(askInTheChat(service, riderId, "100")).hasStatusOk().bodyJson().extractingPath("$.amountPaise").isEqualTo((int) FARE); // still the first one
        assertThat(status()).isEqualTo("PAID");
        assertThat(account("PROVIDER")).isEqualTo(FARE); // no money moved
        Integer id = db.sql("select r.id from refund r join payment p on p.id = r.payment_id where p.booking_id = ?").param(booking).query(Integer.class).single();
        for (String path : List.of("/refunds/" + id + "/approve", "/bookings/" + booking + "/refunds")) {
            assertThat(post(service, path, "x", "{\"amountPaise\":1,\"reason\":\"x\"}")).as(path).hasStatus(403); // a service cannot approve
        }
        assertThat(askInTheChat(FINANCE, riderId, "null")).hasStatus(403);
        assertThat(mvc.get().uri("/api/v1/payments/refunds?sort=-createdAt&size=1").with(FINANCE)).bodyJson().extractingPath("$.items[0].source").isEqualTo("RIDER");
        assertThat(post(FINANCE, "/refunds/" + id + "/approve", "", "")).hasStatusOk();
        assertThat(status()).isEqualTo("REFUNDED");
    }

    private void ended(PaymentMethod method, long amount, long discount, Long business) {
        kafka.send(PaymentRequested.of(booking, rider, driver, amount, method, PaymentReason.RIDE, discount, business, CurrencyCode.INR));
    }

    @Test
    void thePlatformPaysTheDiscount() throws Exception {
        ended(PaymentMethod.ONLINE, 30_000, 6_601, null);
        awaitStatus(PaymentStatus.PENDING);
        String order = JsonPath.read(post(rider(), "/bookings/" + booking + "/orders", "a", "").getResponse().getContentAsString(), "$.orderId");
        checkout(order, MockPaymentProvider.Outcome.SUCCEED);
        awaitStatus(PaymentStatus.PAID);
        assertThat(List.of(account("PROVIDER"), account("PROMOTION"), account("DRIVER"), account("COMMISSION"))).containsExactly(30_000L, 6_601L, -29_281L, -7_320L); // as for the full price
        post(FINANCE, "/refunds/" + refundId(10_001, "p1") + "/approve", "", "");
        post(FINANCE, "/refunds/" + refundId(19_999, "p2") + "/approve", "", "");
        assertThat(List.of(account("PROVIDER"), account("PROMOTION"), account("DRIVER"), account("COMMISSION"))).containsOnly(0L);
    }

    @Test
    void aFreeRideIsPaidAtOnce() {
        ended(PaymentMethod.ONLINE, 0, 10_000, null);
        awaitStatus(PaymentStatus.PAID);
        assertThat(account("DRIVER")).isEqualTo(-8_000);
    }

    @Test
    void aCompanyPaysOneInvoice() throws Exception {
        long company = 50_000 + booking;
        long admin = 60_000 + booking;
        kafka.send(BusinessChanged.of(company, "Acme", null, "Street 1", List.of(admin), 3, CurrencyCode.INR));
        kafka.send(BusinessChanged.of(company, "Old name", null, "Street 1", List.of(rider), 2, CurrencyCode.INR)); // late
        Awaitility.await().until(() -> db.sql("select count(*) from business where id = ? and revision = 3").param(company).query(Long.class).single() == 1);
        ended(PaymentMethod.BUSINESS, FARE, 0, company);
        awaitStatus(PaymentStatus.PAID);
        assertThat(account("BUSINESS")).isEqualTo(FARE);
        post(FINANCE, "/refunds/" + refundId(1_000, "b1") + "/approve", "", "");
        assertThat(status()).isEqualTo("PARTIALLY_REFUNDED");
        assertThat(db.sql("select count(*) from mock_refund r join refund f on r.idempotency_key = concat('refund-', f.id) join payment p on p.id = f.payment_id where p.booking_id = ?")
                .param(booking).query(Long.class).single()).isZero();

        RequestPostProcessor companyAdmin = as(String.valueOf(admin), "ROLE_RIDER");
        assertThat(mvc.get().uri("/api/v1/payments/invoices/mine").with(companyAdmin)).hasStatusOk().bodyJson().isLenientlyEqualTo("{\"openPaise\":35601,\"invoices\":[]}");
        assertThat(mvc.get().uri("/api/v1/payments/invoices/mine").with(rider())).hasStatus(404);
        invoices.closeMonth(); // this month is not over
        assertThat(db.sql("select count(*) from invoice where business_id = ?").param(company).query(Long.class).single()).isZero();
        try (var pool = Executors.newFixedThreadPool(4)) {
            List<Callable<Boolean>> runs = IntStream.range(0, 4).<Callable<Boolean>>mapToObj(i -> () -> {
                invoices.closeUntil(Instant.now().plusSeconds(60));
                return true;
            }).toList();
            assertThat(pool.invokeAll(runs).stream().map(f -> f.resultNow())).containsOnly(true);
        }
        Long invoice = db.sql("select id from invoice where business_id = ?").param(company).query(Long.class).single(); // one, not four
        String path = "/api/v1/payments/invoices/" + invoice;
        assertThat(mvc.get().uri(path).with(companyAdmin)).hasStatusOk().bodyJson()
                .isLenientlyEqualTo("{\"invoice\":{\"name\":\"Acme\",\"totalPaise\":35601,\"paidAt\":null},\"lines\":[{\"amountPaise\":36601},{\"amountPaise\":-1000}]}");
        assertThat(mvc.get().uri(path + "/export").with(companyAdmin)).hasStatusOk().bodyText().contains("bookingId", "36601");
        assertThat(mvc.get().uri(path).with(rider())).hasStatus(404);
        assertThat(mvc.get().uri(path).with(FINANCE)).hasStatusOk();
        assertThat(mvc.get().uri("/api/v1/payments/invoices").with(companyAdmin)).hasStatus(403);
        assertThat(mvc.get().uri("/api/v1/payments/invoices?paid=false&businessId=" + company).with(FINANCE)).bodyJson().extractingPath("$.items.length()").isEqualTo(1);
        assertThat(post(FINANCE, "/invoices", "", "{\"businessId\":" + company + "}")).hasStatus(409); // nothing new

        assertThat(post(companyAdmin, "/invoices/" + invoice + "/paid", "", "{\"note\":\"x\"}")).hasStatus(403);
        assertThat(post(FINANCE, "/invoices/" + invoice + "/paid", "", "{\"note\":\"Transfer 77\"}")).hasStatusOk();
        assertThat(post(FINANCE, "/invoices/" + invoice + "/paid", "", "{\"note\":\"Transfer 77\"}")).hasStatus(409);
        assertThat(db.sql("select sum(e.amount_paise) from ledger_entry e join ledger_transaction t on t.id = e.transaction_id where e.account = 'BUSINESS' and (t.reference = ? or t.payment_id = (select id from payment where booking_id = ?))")
                .params("invoice-" + invoice, booking).query(Long.class).single()).isZero();
        assertThat(mvc.get().uri("/api/v1/payments/invoices/mine").with(companyAdmin)).bodyJson().extractingPath("$.openPaise").isEqualTo(0); // the payment is not on the next one
    }

    @Test
    void currenciesStayApart() throws Exception {
        rideEnded(PaymentMethod.CASH);
        assertThat(post(driver(), "/bookings/" + booking + "/cash", "", "")).hasStatusOk();
        long inLondon = booking + 700_000;
        kafka.send(PaymentRequested.of(inLondon, rider, driver, 1_250, PaymentMethod.ONLINE, PaymentReason.RIDE, 0, null, CurrencyCode.GBP));
        Awaitility.await().until(() -> db.sql("select count(*) from payment where booking_id = ?").param(inLondon).query(Long.class).single() == 1);
        MvcTestResult order = post(rider(), "/bookings/" + inLondon + "/orders", "a", "");
        assertThat(order).hasStatusOk().bodyJson().isLenientlyEqualTo("{\"amountPaise\":1250,\"currency\":\"GBP\"}");
        checkout(JsonPath.read(order.getResponse().getContentAsString(), "$.orderId"), MockPaymentProvider.Outcome.SUCCEED);
        Awaitility.await().until(() -> db.sql("select status from payment where booking_id = ?").param(inLondon).query(String.class).single().equals("PAID"));

        assertThat(mvc.get().uri("/api/v1/payments/earnings").with(driver())).bodyJson().extractingPath("$[*].currency").asArray().containsExactly("INR", "GBP");
        assertThat(mvc.get().uri("/api/v1/payments/earnings").with(driver())).bodyJson().extractingPath("$[1].earnedPaise").isEqualTo(1_000);
        assertThat(mvc.get().uri("/api/v1/payments/earnings/days").with(driver())).bodyJson().extractingPath("$[?(@.currency=='GBP')].commissionPaise").asArray().containsExactly(250);
        assertThat(mvc.get().uri("/api/v1/payments/ledger").with(FINANCE)).bodyJson().extractingPath("$.accounts[?(@.currency=='GBP' && @.account=='COMMISSION')].amountPaise")
                .asArray().contains(-250);
    }

    @Test
    void errorsComeInTheLanguageOfTheCaller() {
        rideEnded(PaymentMethod.ONLINE);
        String path = "/api/v1/payments/bookings/" + booking + "/cash";
        assertThat(mvc.post().uri(path).with(driver()).header("Accept-Language", "hi")).hasStatus(409).bodyJson().extractingPath("$.detail").isEqualTo("इस राइड का भुगतान ऑनलाइन होता है।");
        assertThat(mvc.post().uri(path).with(driver()).header("Accept-Language", "ar")).bodyJson().extractingPath("$.detail").asString().contains("الإنترنت");
        assertThat(mvc.post().uri(path).with(driver()).header("Accept-Language", "fr")).bodyJson().extractingPath("$.detail").isEqualTo("This ride is paid online.");
        assertThat(mvc.post().uri("/api/v1/payments/bookings/" + booking + "/refunds").with(FINANCE).header("Idempotency-Key", "x").header("Accept-Language", "hi")
                .contentType(MediaType.APPLICATION_JSON).content("{\"amountPaise\":1,\"reason\":\"\"}")).hasStatus(400).bodyJson().extractingPath("$.errors.reason").isEqualTo("यह खाली नहीं हो सकता");
    }
}
