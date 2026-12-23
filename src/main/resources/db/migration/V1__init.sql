-- Tomato Live initial schema
-- All identifiers are UUIDs. Timestamps are stored with time zone (UTC).

CREATE TABLE users (
    id            UUID PRIMARY KEY,
    email         VARCHAR(255) NOT NULL,
    password_hash VARCHAR(100) NOT NULL,
    role          VARCHAR(20)  NOT NULL CHECK (role IN ('CUSTOMER', 'RESTAURANT', 'RIDER', 'ADMIN')),
    enabled       BOOLEAN      NOT NULL DEFAULT TRUE,
    created_at    TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at    TIMESTAMPTZ  NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX ux_users_email ON users (lower(email));

CREATE TABLE customers (
    id         UUID PRIMARY KEY,
    user_id    UUID         NOT NULL UNIQUE REFERENCES users (id) ON DELETE CASCADE,
    name       VARCHAR(120) NOT NULL,
    phone      VARCHAR(30),
    created_at TIMESTAMPTZ  NOT NULL DEFAULT now()
);

CREATE TABLE restaurants (
    id                 UUID PRIMARY KEY,
    user_id            UUID             NOT NULL UNIQUE REFERENCES users (id) ON DELETE CASCADE,
    name               VARCHAR(160)     NOT NULL,
    address            VARCHAR(255),
    lat                DOUBLE PRECISION NOT NULL CHECK (lat BETWEEN -90 AND 90),
    lng                DOUBLE PRECISION NOT NULL CHECK (lng BETWEEN -180 AND 180),
    prep_time_minutes  INTEGER          NOT NULL DEFAULT 20 CHECK (prep_time_minutes > 0),
    created_at         TIMESTAMPTZ      NOT NULL DEFAULT now(),
    updated_at         TIMESTAMPTZ      NOT NULL DEFAULT now()
);

CREATE TABLE menu_items (
    id            UUID PRIMARY KEY,
    restaurant_id UUID           NOT NULL REFERENCES restaurants (id) ON DELETE CASCADE,
    name          VARCHAR(160)   NOT NULL,
    price         NUMERIC(12, 2) NOT NULL CHECK (price >= 0),
    available     BOOLEAN        NOT NULL DEFAULT TRUE,
    created_at    TIMESTAMPTZ    NOT NULL DEFAULT now()
);
CREATE INDEX ix_menu_items_restaurant ON menu_items (restaurant_id);

CREATE TABLE riders (
    id           UUID PRIMARY KEY,
    user_id      UUID         NOT NULL UNIQUE REFERENCES users (id) ON DELETE CASCADE,
    name         VARCHAR(120) NOT NULL,
    phone        VARCHAR(30),
    capacity     INTEGER      NOT NULL DEFAULT 1 CHECK (capacity BETWEEN 1 AND 20),
    online       BOOLEAN      NOT NULL DEFAULT FALSE,
    last_seen_at TIMESTAMPTZ,
    created_at   TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at   TIMESTAMPTZ  NOT NULL DEFAULT now()
);

CREATE TABLE orders (
    id              UUID PRIMARY KEY,
    customer_id     UUID           NOT NULL REFERENCES customers (id),
    restaurant_id   UUID           NOT NULL REFERENCES restaurants (id),
    rider_id        UUID           REFERENCES riders (id),
    status          VARCHAR(20)    NOT NULL CHECK (status IN ('PLACED', 'ACCEPTED', 'READY', 'PICKED_UP', 'DELIVERED', 'CANCELLED')),
    payment_status  VARCHAR(20)    NOT NULL DEFAULT 'PENDING' CHECK (payment_status IN ('PENDING', 'PAID', 'FAILED', 'REFUNDED')),
    subtotal        NUMERIC(12, 2) NOT NULL CHECK (subtotal >= 0),
    delivery_fee    NUMERIC(12, 2) NOT NULL DEFAULT 0 CHECK (delivery_fee >= 0),
    total           NUMERIC(12, 2) NOT NULL CHECK (total >= 0 AND total = subtotal + delivery_fee),
    currency        VARCHAR(3)     NOT NULL DEFAULT 'INR',
    delivery_lat    DOUBLE PRECISION NOT NULL CHECK (delivery_lat BETWEEN -90 AND 90),
    delivery_lng    DOUBLE PRECISION NOT NULL CHECK (delivery_lng BETWEEN -180 AND 180),
    notes           VARCHAR(500),
    eta_seconds     INTEGER,
    delay_reason    VARCHAR(30),
    cancel_reason   VARCHAR(255),
    placed_at       TIMESTAMPTZ    NOT NULL DEFAULT now(),
    accepted_at     TIMESTAMPTZ,
    ready_at        TIMESTAMPTZ,
    picked_up_at    TIMESTAMPTZ,
    delivered_at    TIMESTAMPTZ,
    cancelled_at    TIMESTAMPTZ,
    created_at      TIMESTAMPTZ    NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ    NOT NULL DEFAULT now()
);
CREATE INDEX ix_orders_customer ON orders (customer_id, created_at DESC);
CREATE INDEX ix_orders_restaurant ON orders (restaurant_id, status);
CREATE INDEX ix_orders_rider ON orders (rider_id, status);

CREATE TABLE order_items (
    id           UUID PRIMARY KEY,
    order_id     UUID           NOT NULL REFERENCES orders (id) ON DELETE CASCADE,
    menu_item_id UUID           REFERENCES menu_items (id),
    name         VARCHAR(160)   NOT NULL,
    quantity     INTEGER        NOT NULL CHECK (quantity > 0),
    unit_price   NUMERIC(12, 2) NOT NULL CHECK (unit_price >= 0),
    line_total   NUMERIC(12, 2) NOT NULL CHECK (line_total >= 0)
);
CREATE INDEX ix_order_items_order ON order_items (order_id);

CREATE TABLE payments (
    id                UUID PRIMARY KEY,
    order_id          UUID           NOT NULL UNIQUE REFERENCES orders (id),
    amount            NUMERIC(12, 2) NOT NULL CHECK (amount >= 0),
    status            VARCHAR(20)    NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'SUCCEEDED', 'FAILED')),
    provider_event_id VARCHAR(255),
    paid_at           TIMESTAMPTZ,
    created_at        TIMESTAMPTZ    NOT NULL DEFAULT now(),
    updated_at        TIMESTAMPTZ    NOT NULL DEFAULT now()
);

CREATE TABLE payment_events (
    id           VARCHAR(255) PRIMARY KEY,
    type         VARCHAR(80)    NOT NULL,
    order_id     UUID,
    amount       NUMERIC(12, 2),
    payload      TEXT           NOT NULL,
    outcome      VARCHAR(30)    NOT NULL,
    received_at  TIMESTAMPTZ    NOT NULL DEFAULT now(),
    processed_at TIMESTAMPTZ
);

CREATE TABLE idempotency_keys (
    id              UUID PRIMARY KEY,
    user_id         UUID         NOT NULL,
    idem_key        VARCHAR(255) NOT NULL,
    request_hash    VARCHAR(64)  NOT NULL,
    order_id        UUID         REFERENCES orders (id),
    response_status INTEGER,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT ux_idempotency_user_key UNIQUE (user_id, idem_key)
);

CREATE TABLE rider_locations (
    rider_id   UUID PRIMARY KEY REFERENCES riders (id) ON DELETE CASCADE,
    lat        DOUBLE PRECISION NOT NULL,
    lng        DOUBLE PRECISION NOT NULL,
    updated_at TIMESTAMPTZ      NOT NULL DEFAULT now()
);

CREATE TABLE rider_reservations (
    id          UUID PRIMARY KEY,
    rider_id    UUID        NOT NULL REFERENCES riders (id),
    order_id    UUID        NOT NULL REFERENCES orders (id),
    expires_at  TIMESTAMPTZ NOT NULL,
    status      VARCHAR(20) NOT NULL CHECK (status IN ('ACTIVE', 'RELEASED', 'FULFILLED')),
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    released_at TIMESTAMPTZ
);
-- At most one live reservation per order (prevents double assignment at the storage layer).
CREATE UNIQUE INDEX ux_reservations_active_order ON rider_reservations (order_id) WHERE status = 'ACTIVE';
-- A rider can never hold two live reservations for the same order.
CREATE UNIQUE INDEX ux_reservations_active_rider_order ON rider_reservations (rider_id, order_id) WHERE status = 'ACTIVE';
CREATE INDEX ix_reservations_rider_active ON rider_reservations (rider_id) WHERE status = 'ACTIVE';

-- Storage-level capacity guard: serialises inserts per rider and rejects any reservation
-- that would push the rider past its capacity. The service layer checks first; this is
-- the invariant backstop that no concurrent worker can bypass.
CREATE FUNCTION enforce_rider_capacity() RETURNS trigger AS $$
DECLARE
    rider_capacity INTEGER;
    active_count   INTEGER;
BEGIN
    IF NEW.status <> 'ACTIVE' THEN
        RETURN NEW;
    END IF;
    SELECT capacity INTO rider_capacity FROM riders WHERE id = NEW.rider_id FOR UPDATE;
    IF rider_capacity IS NULL THEN
        RAISE EXCEPTION 'rider % does not exist', NEW.rider_id USING ERRCODE = 'foreign_key_violation';
    END IF;
    SELECT count(*) INTO active_count
      FROM rider_reservations
     WHERE rider_id = NEW.rider_id AND status = 'ACTIVE';
    IF active_count >= rider_capacity THEN
        RAISE EXCEPTION 'rider % at capacity (% / %)', NEW.rider_id, active_count, rider_capacity
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_rider_capacity
    BEFORE INSERT ON rider_reservations
    FOR EACH ROW EXECUTE FUNCTION enforce_rider_capacity();

CREATE TABLE rider_offers (
    id             UUID PRIMARY KEY,
    order_id       UUID        NOT NULL REFERENCES orders (id),
    rider_id       UUID        NOT NULL REFERENCES riders (id),
    reservation_id UUID        NOT NULL REFERENCES rider_reservations (id),
    status         VARCHAR(20) NOT NULL CHECK (status IN ('PENDING', 'ACCEPTED', 'DECLINED', 'EXPIRED', 'CANCELLED')),
    expires_at     TIMESTAMPTZ NOT NULL,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    responded_at   TIMESTAMPTZ
);
-- One live offer per order at any instant: the core anti-double-dispatch constraint.
CREATE UNIQUE INDEX ux_offers_pending_order ON rider_offers (order_id) WHERE status = 'PENDING';
CREATE INDEX ix_offers_rider_status ON rider_offers (rider_id, status);
CREATE INDEX ix_offers_pending_expiry ON rider_offers (expires_at) WHERE status = 'PENDING';

CREATE TABLE assignments (
    id          UUID PRIMARY KEY,
    order_id    UUID        NOT NULL REFERENCES orders (id),
    rider_id    UUID        NOT NULL REFERENCES riders (id),
    offer_id    UUID        NOT NULL REFERENCES rider_offers (id),
    status      VARCHAR(20) NOT NULL CHECK (status IN ('ACTIVE', 'COMPLETED', 'CANCELLED')),
    assigned_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    ended_at    TIMESTAMPTZ
);
-- An order can never have two active assignments.
CREATE UNIQUE INDEX ux_assignments_active_order ON assignments (order_id) WHERE status = 'ACTIVE';
CREATE INDEX ix_assignments_rider_active ON assignments (rider_id) WHERE status = 'ACTIVE';

CREATE TABLE dispatch_jobs (
    id           UUID PRIMARY KEY,
    order_id     UUID        NOT NULL REFERENCES orders (id),
    status       VARCHAR(20) NOT NULL CHECK (status IN ('QUEUED', 'RUNNING', 'WAITING_OFFER', 'COMPLETED', 'FAILED')),
    attempts     INTEGER     NOT NULL DEFAULT 0,
    run_after    TIMESTAMPTZ NOT NULL DEFAULT now(),
    locked_by    VARCHAR(100),
    locked_until TIMESTAMPTZ,
    last_error   TEXT,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at   TIMESTAMPTZ NOT NULL DEFAULT now()
);
-- Only one non-terminal dispatch job may exist per order.
CREATE UNIQUE INDEX ux_dispatch_jobs_active_order ON dispatch_jobs (order_id)
    WHERE status IN ('QUEUED', 'RUNNING', 'WAITING_OFFER');
CREATE INDEX ix_dispatch_jobs_poll ON dispatch_jobs (status, run_after);

CREATE TABLE outbox_events (
    id             UUID PRIMARY KEY,
    aggregate_type VARCHAR(60)  NOT NULL,
    aggregate_id   UUID         NOT NULL,
    event_type     VARCHAR(80)  NOT NULL,
    payload        TEXT         NOT NULL,
    status         VARCHAR(20)  NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'PUBLISHED', 'FAILED')),
    attempts       INTEGER      NOT NULL DEFAULT 0,
    created_at     TIMESTAMPTZ  NOT NULL DEFAULT now(),
    published_at   TIMESTAMPTZ
);
CREATE INDEX ix_outbox_pending ON outbox_events (status, created_at);
