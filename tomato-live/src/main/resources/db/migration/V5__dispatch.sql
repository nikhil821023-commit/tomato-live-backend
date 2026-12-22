CREATE TABLE dispatch_offers (
    id           UUID PRIMARY KEY,
    order_id     UUID        NOT NULL REFERENCES orders(id),
    rider_id     UUID        NOT NULL REFERENCES users(id),
    status       VARCHAR(12) NOT NULL,
    offered_at   TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    expires_at   TIMESTAMPTZ NOT NULL,
    responded_at TIMESTAMPTZ,
    CONSTRAINT chk_offer_status
        CHECK (status IN ('PENDING', 'ACCEPTED', 'EXPIRED', 'DECLINED', 'CANCELLED'))
);

-- Safety nets: the database itself refuses two live offers or two winners for one order
CREATE UNIQUE INDEX uq_one_pending_offer_per_order  ON dispatch_offers(order_id) WHERE status = 'PENDING';
CREATE UNIQUE INDEX uq_one_accepted_offer_per_order ON dispatch_offers(order_id) WHERE status = 'ACCEPTED';

CREATE INDEX idx_offers_order         ON dispatch_offers(order_id);
CREATE INDEX idx_offers_rider_pending ON dispatch_offers(rider_id)   WHERE status = 'PENDING';
CREATE INDEX idx_offers_expiry        ON dispatch_offers(expires_at) WHERE status = 'PENDING';