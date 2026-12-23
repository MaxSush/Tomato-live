CREATE TABLE payment_webhook_events (
                event_id    VARCHAR(255) PRIMARY KEY,
                event_type  VARCHAR(100) NOT NULL,
                order_id    UUID,
                received_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_payment_webhook_events_order_id ON payment_webhook_events (order_id) WHERE order_id IS NOT NULL;