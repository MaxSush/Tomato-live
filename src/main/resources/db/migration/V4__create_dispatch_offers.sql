CREATE TABLE dispatch_offers (
             id         UUID        PRIMARY KEY,
             order_id   UUID        NOT NULL REFERENCES orders(id) ON DELETE CASCADE,
             rider_id   UUID        NOT NULL REFERENCES riders(actor_id) ON DELETE CASCADE,
             status     VARCHAR(20) NOT NULL,
             expires_at TIMESTAMPTZ NOT NULL,
             created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
             updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
             CONSTRAINT chk_dispatch_offers_status
                 CHECK (status IN ('PENDING', 'ACCEPTED', 'EXPIRED', 'CANCELLED'))
);

-- At most one active PENDING offer per order at any instant
CREATE UNIQUE INDEX uq_dispatch_offers_one_pending_per_order ON dispatch_offers (order_id) WHERE status = 'PENDING';

-- At most one ACCEPTED offer per order ever (zero double assignment safety net)
CREATE UNIQUE INDEX uq_dispatch_offers_one_accepted_per_order ON dispatch_offers (order_id) WHERE status = 'ACCEPTED';

-- Fast lookup for GET /api/riders/:id/offers
CREATE INDEX idx_dispatch_offers_rider_pending ON dispatch_offers (rider_id, expires_at) WHERE status = 'PENDING';

-- Fast lookup for excluding previously offered riders during rotation
CREATE INDEX idx_dispatch_offers_order_rider ON dispatch_offers (order_id, rider_id);