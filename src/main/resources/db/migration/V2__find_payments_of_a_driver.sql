CREATE INDEX idx_payment_driver ON payment (driver_id);
CREATE INDEX idx_ledger_transaction_payment ON ledger_transaction (payment_id);
