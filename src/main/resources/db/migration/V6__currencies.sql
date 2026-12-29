-- Everything that belongs to one payment has its currency, and a transaction in the ledger never mixes two.
ALTER TABLE payment ADD currency VARCHAR(3) NOT NULL DEFAULT 'INR' AFTER amount_paise;
ALTER TABLE ledger_transaction ADD currency VARCHAR(3) NOT NULL DEFAULT 'INR';
ALTER TABLE business ADD currency VARCHAR(3) NOT NULL DEFAULT 'INR';
ALTER TABLE invoice ADD currency VARCHAR(3) NOT NULL DEFAULT 'INR';
ALTER TABLE mock_order ADD currency VARCHAR(3) NOT NULL DEFAULT 'INR';
