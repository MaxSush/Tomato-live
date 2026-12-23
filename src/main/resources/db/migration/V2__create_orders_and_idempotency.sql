CREATE TABLE orders (
            id              UUID PRIMARY KEY,
            customer_id     UUID NOT NULL REFERENCES actors(id),
            restaurant_id   UUID NOT NULL REFERENCES actors(id),
            rider_id        UUID REFERENCES riders(actor_id),
            status          VARCHAR(20) NOT NULL CHECK (status IN ('PLACED', 'ACCEPTED', 'READY', 'PICKED_UP', 'DELIVERED', 'CANCELLED')),
            payment_status  VARCHAR(20) NOT NULL CHECK (payment_status IN ('PENDING', 'SUCCEEDED', 'FAILED')),
            total           NUMERIC(12, 2) NOT NULL CHECK (total > 0),
            items_json      TEXT NOT NULL,
            pickup_lat      DOUBLE PRECISION NOT NULL,
            pickup_lng      DOUBLE PRECISION NOT NULL,
            dropoff_lat     DOUBLE PRECISION NOT NULL,
            dropoff_lng     DOUBLE PRECISION NOT NULL,
            created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
            accepted_at     TIMESTAMPTZ,
            ready_at        TIMESTAMPTZ,
            picked_up_at    TIMESTAMPTZ,
            delivered_at    TIMESTAMPTZ,
            cancelled_at    TIMESTAMPTZ,
            updated_at      TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_orders_customer_id ON orders (customer_id);
CREATE INDEX idx_orders_restaurant_id ON orders (restaurant_id);
CREATE INDEX idx_orders_rider_id ON orders (rider_id) WHERE rider_id IS NOT NULL;
CREATE INDEX idx_orders_status ON orders (status);

CREATE TABLE idempotency_keys (
              idempotency_key VARCHAR(255) NOT NULL,
              customer_id     UUID NOT NULL REFERENCES actors(id),
              request_hash    VARCHAR(64) NOT NULL,
              order_id        UUID NOT NULL REFERENCES orders(id),
              response_json   TEXT NOT NULL,
              created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
              PRIMARY KEY (idempotency_key, customer_id)
);