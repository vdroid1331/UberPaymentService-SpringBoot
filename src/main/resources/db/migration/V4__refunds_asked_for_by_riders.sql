-- Who asked for a refund: STAFF, or the RIDER through the support chat
ALTER TABLE refund ADD COLUMN source VARCHAR(16) NOT NULL DEFAULT 'STAFF' AFTER requested_by;
