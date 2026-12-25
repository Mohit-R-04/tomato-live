-- Bonus features: route batching (2 orders on one route to one rider) and surge-aware assignment.

-- Offer created for a rider who already holds an active assignment: the new order is batched
-- onto that rider's route together with this existing order.
ALTER TABLE rider_offers ADD COLUMN IF NOT EXISTS batch_with_order_id UUID NULL;

-- Surge factor observed for the order's pickup zone when the offer was created (1.00 = normal).
ALTER TABLE rider_offers ADD COLUMN IF NOT EXISTS surge_multiplier NUMERIC(4, 2) NOT NULL DEFAULT 1.00;

-- Assignments that share a batch_id belong to the same rider route (max 2 orders per batch).
ALTER TABLE assignments ADD COLUMN IF NOT EXISTS batch_id UUID NULL;

CREATE INDEX IF NOT EXISTS ix_assignments_batch ON assignments (batch_id) WHERE batch_id IS NOT NULL;
-- Surge demand query: READY, unassigned orders per restaurant.
CREATE INDEX IF NOT EXISTS ix_orders_ready_restaurant ON orders (restaurant_id) WHERE status = 'READY';
