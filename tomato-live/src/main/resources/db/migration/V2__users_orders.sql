CREATE TABLE users (
    id            UUID PRIMARY KEY,
    name          VARCHAR(120) NOT NULL,
    email         VARCHAR(200) UNIQUE,
    password_hash VARCHAR(100),
    role          VARCHAR(20)  NOT NULL,
    lat           DOUBLE PRECISION,
    lng           DOUBLE PRECISION,
    created_at    TIMESTAMPTZ  NOT NULL DEFAULT now()
);
CREATE INDEX idx_users_role ON users(role);

CREATE TABLE orders (
    id              UUID PRIMARY KEY,
    customer_id     UUID NOT NULL REFERENCES users(id),
    restaurant_id   UUID NOT NULL REFERENCES users(id),
    rider_id        UUID REFERENCES users(id),
    status          VARCHAR(20)   NOT NULL,
    total           NUMERIC(12,2) NOT NULL,
    paid            BOOLEAN       NOT NULL DEFAULT FALSE,
    delivery_lat    DOUBLE PRECISION,
    delivery_lng    DOUBLE PRECISION,
    idempotency_key VARCHAR(100)  NOT NULL,
    request_hash    VARCHAR(64)   NOT NULL,
    version         BIGINT        NOT NULL DEFAULT 0,
    created_at      TIMESTAMPTZ   NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ   NOT NULL DEFAULT now(),
    CONSTRAINT uq_orders_customer_key UNIQUE (customer_id, idempotency_key)
);
CREATE INDEX idx_orders_status     ON orders(status);
CREATE INDEX idx_orders_rider      ON orders(rider_id);
CREATE INDEX idx_orders_restaurant ON orders(restaurant_id);

CREATE TABLE order_items (
    order_id   UUID          NOT NULL REFERENCES orders(id) ON DELETE CASCADE,
    name       VARCHAR(120)  NOT NULL,
    quantity   INT           NOT NULL,
    unit_price NUMERIC(12,2) NOT NULL
);
CREATE INDEX idx_order_items_order ON order_items(order_id);

CREATE TABLE order_events (
    id          BIGSERIAL PRIMARY KEY,
    order_id    UUID        NOT NULL REFERENCES orders(id),
    from_status VARCHAR(20),
    to_status   VARCHAR(20) NOT NULL,
    actor_id    UUID,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_order_events_order ON order_events(order_id, created_at);