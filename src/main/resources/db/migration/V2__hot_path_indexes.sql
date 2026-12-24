-- Indexes for the dispatch/offer hot paths.
-- V1 only had a partial unique index on PENDING offers / ACTIVE reservations; the queries
-- that look up an order's offers/reservations/assignments across all states relied on small
-- table scans. These keep them indexed as the tables grow.

CREATE INDEX IF NOT EXISTS ix_offers_order ON rider_offers (order_id);
CREATE INDEX IF NOT EXISTS ix_reservations_order ON rider_reservations (order_id, created_at);
CREATE INDEX IF NOT EXISTS ix_assignments_order ON assignments (order_id);
CREATE INDEX IF NOT EXISTS ix_payment_events_order ON payment_events (order_id);
