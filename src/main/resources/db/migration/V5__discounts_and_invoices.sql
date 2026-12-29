-- The platform pays the discount, so the driver earns from amount and discount together.
ALTER TABLE payment
    ADD discount_paise BIGINT NOT NULL DEFAULT 0 AFTER amount_paise,
    ADD business_id    BIGINT NULL,
    ADD INDEX idx_payment_business (business_id),
    -- A discount can cover the whole fare
    DROP CHECK ck_payment_amount,
    ADD CONSTRAINT ck_payment_amount CHECK (amount_paise >= 0 AND amount_paise + discount_paise > 0 AND refunded_paise BETWEEN 0 AND amount_paise);

-- An invoice that is paid belongs to no single payment.
ALTER TABLE ledger_transaction MODIFY payment_id BIGINT NULL;

-- A copy of what the entity service knows about companies.
CREATE TABLE business
(
    id              BIGINT       NOT NULL PRIMARY KEY,
    name            VARCHAR(120) NOT NULL,
    gstin           VARCHAR(15)  NULL,
    billing_address VARCHAR(255) NOT NULL,
    revision        INT          NOT NULL
);

CREATE TABLE business_admin
(
    business_id BIGINT NOT NULL,
    rider_id    BIGINT NOT NULL,
    PRIMARY KEY (business_id, rider_id),
    INDEX idx_business_admin_rider (rider_id)
);

-- Name and address are those of the day it was made.
CREATE TABLE invoice
(
    id              BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    business_id     BIGINT       NOT NULL,
    name            VARCHAR(120) NOT NULL,
    gstin           VARCHAR(15)  NULL,
    billing_address VARCHAR(255) NOT NULL,
    total_paise     BIGINT       NOT NULL,
    created_at      DATETIME(6)  NOT NULL,
    paid_at         DATETIME(6)  NULL,
    paid_note       VARCHAR(255) NULL,
    CONSTRAINT fk_invoice_business FOREIGN KEY (business_id) REFERENCES business (id),
    INDEX idx_invoice_created (created_at)
);

-- Each entry of the ledger is on one invoice at most, whatever happens.
CREATE TABLE invoice_line
(
    ledger_entry_id BIGINT NOT NULL PRIMARY KEY,
    invoice_id      BIGINT NOT NULL,
    CONSTRAINT fk_invoice_line_invoice FOREIGN KEY (invoice_id) REFERENCES invoice (id),
    CONSTRAINT fk_invoice_line_entry FOREIGN KEY (ledger_entry_id) REFERENCES ledger_entry (id)
);
