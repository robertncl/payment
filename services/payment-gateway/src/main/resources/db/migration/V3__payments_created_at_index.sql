-- Unfiltered newest-first listing (GET /api/payments without merchantId) orders by created_at
-- with a LIMIT. The only secondary index leads with merchant_id, so that query scanned and
-- sorted the whole table on every call; this index lets it read the newest rows in order.
CREATE INDEX idx_payments_created ON payments (created_at);
