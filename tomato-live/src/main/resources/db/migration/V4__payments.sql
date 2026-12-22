
CREATE TABLE payment_events (
    id          VARCHAR(100)  PRIMARY KEY,
    type        VARCHAR(60)   NOT NULL,
    order_id    UUID          NOT NULL REFERENCES orders(id),
    amount      NUMERIC(12,2) NOT NULL,
    received_at TIMESTAMPTZ   NOT NULL DEFAULT now()
);
CREATE INDEX idx_payment_events_order ON payment_events(order_id);