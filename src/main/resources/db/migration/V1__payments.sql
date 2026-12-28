-- All amounts are whole paise. IDs of bookings, riders and drivers point to other services, so there are no foreign keys.
CREATE TABLE payment
(
    id               BIGINT      NOT NULL AUTO_INCREMENT PRIMARY KEY,
    booking_id       BIGINT      NOT NULL,
    rider_id         BIGINT      NOT NULL,
    driver_id        BIGINT      NOT NULL,
    reason           VARCHAR(32) NOT NULL,
    method           VARCHAR(32) NOT NULL,
    status           VARCHAR(32) NOT NULL,
    amount_paise     BIGINT      NOT NULL,
    commission_paise BIGINT      NOT NULL,
    refunded_paise   BIGINT      NOT NULL DEFAULT 0,
    paid_order_id    BIGINT      NULL,
    created_at       DATETIME(6) NOT NULL,
    updated_at       DATETIME(6) NOT NULL,
    paid_at          DATETIME(6) NULL,
    CONSTRAINT uc_payment_booking UNIQUE (booking_id),
    CONSTRAINT ck_payment_amount CHECK (amount_paise > 0 AND refunded_paise BETWEEN 0 AND amount_paise),
    INDEX idx_payment_rider (rider_id)
);

-- One try to pay, at the provider.
CREATE TABLE payment_order
(
    id                  BIGINT      NOT NULL AUTO_INCREMENT PRIMARY KEY,
    payment_id          BIGINT      NOT NULL,
    idempotency_key     VARCHAR(64) NOT NULL,
    provider            VARCHAR(32) NOT NULL,
    provider_order_id   VARCHAR(64) NOT NULL,
    provider_payment_id VARCHAR(64) NULL,
    status              VARCHAR(32) NOT NULL,
    created_at          DATETIME(6) NOT NULL,
    CONSTRAINT uc_payment_order_key UNIQUE (payment_id, idempotency_key),
    CONSTRAINT uc_payment_order_provider UNIQUE (provider_order_id),
    CONSTRAINT fk_payment_order_payment FOREIGN KEY (payment_id) REFERENCES payment (id),
    INDEX idx_payment_order_status (status, created_at)
);

-- Webhooks that were already handled.
CREATE TABLE provider_event
(
    event_id    VARCHAR(64) NOT NULL PRIMARY KEY,
    received_at DATETIME(6) NOT NULL
);

CREATE TABLE refund
(
    id                 BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    payment_id         BIGINT       NOT NULL,
    idempotency_key    VARCHAR(64)  NOT NULL,
    amount_paise       BIGINT       NOT NULL,
    reason             VARCHAR(255) NOT NULL,
    status             VARCHAR(32)  NOT NULL,
    requested_by       BIGINT       NOT NULL,
    decided_by         BIGINT       NULL,
    provider_refund_id VARCHAR(64)  NULL,
    created_at         DATETIME(6)  NOT NULL,
    updated_at         DATETIME(6)  NOT NULL,
    CONSTRAINT uc_refund_key UNIQUE (payment_id, idempotency_key),
    CONSTRAINT ck_refund_amount CHECK (amount_paise > 0),
    CONSTRAINT fk_refund_payment FOREIGN KEY (payment_id) REFERENCES payment (id),
    INDEX idx_refund_status (status)
);

-- Double-entry bookkeeping: the entries of one transaction always add up to zero.
CREATE TABLE ledger_transaction
(
    id         BIGINT      NOT NULL AUTO_INCREMENT PRIMARY KEY,
    payment_id BIGINT      NOT NULL,
    reference  VARCHAR(64) NOT NULL,
    created_at DATETIME(6) NOT NULL,
    CONSTRAINT uc_ledger_reference UNIQUE (reference)
);

CREATE TABLE ledger_entry
(
    id             BIGINT      NOT NULL AUTO_INCREMENT PRIMARY KEY,
    transaction_id BIGINT      NOT NULL,
    account        VARCHAR(32) NOT NULL,
    driver_id      BIGINT      NULL,
    amount_paise   BIGINT      NOT NULL,
    CONSTRAINT fk_ledger_entry_transaction FOREIGN KEY (transaction_id) REFERENCES ledger_transaction (id),
    INDEX idx_ledger_entry_driver (driver_id, account)
);

CREATE TRIGGER ledger_entry_no_update BEFORE UPDATE ON ledger_entry FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Ledger entries are never changed';
CREATE TRIGGER ledger_entry_no_delete BEFORE DELETE ON ledger_entry FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Ledger entries are never deleted';

-- What the pretend provider knows. A real provider keeps this on its own servers.
CREATE TABLE mock_order
(
    id           VARCHAR(64) NOT NULL PRIMARY KEY,
    amount_paise BIGINT      NOT NULL,
    state        VARCHAR(32) NOT NULL,
    payment_id   VARCHAR(64) NULL
);

CREATE TABLE mock_refund
(
    idempotency_key VARCHAR(64) NOT NULL PRIMARY KEY,
    id              VARCHAR(64) NOT NULL,
    payment_id      VARCHAR(64) NOT NULL,
    amount_paise    BIGINT      NOT NULL
);

-- Events are saved with the change they describe and sent to Kafka afterwards.
CREATE TABLE outbox
(
    id         BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    topic      VARCHAR(128) NOT NULL,
    event_key  VARCHAR(128) NOT NULL,
    payload    TEXT         NOT NULL,
    created_at DATETIME(6)  NOT NULL,
    sent_at    DATETIME(6)  NULL,
    INDEX idx_outbox_sent (sent_at, id)
);

-- Events that were already handled, because Kafka can deliver one twice.
CREATE TABLE processed_event
(
    event_id     VARCHAR(64) NOT NULL PRIMARY KEY,
    processed_at DATETIME(6) NOT NULL,
    INDEX idx_processed_event_time (processed_at)
);

