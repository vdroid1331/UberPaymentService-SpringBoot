-- So that staff can see what the provider reported. Older events have none of this.
ALTER TABLE provider_event
    ADD provider_order_id   VARCHAR(64) NULL,
    ADD provider_payment_id VARCHAR(64) NULL,
    ADD state               VARCHAR(32) NULL,
    ADD amount_paise        BIGINT      NULL,
    ADD INDEX idx_provider_event_order (provider_order_id);

CREATE INDEX idx_payment_created ON payment (created_at);
