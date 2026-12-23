CREATE TABLE actors (
        id            UUID PRIMARY KEY,
        role          VARCHAR(20) NOT NULL CHECK (role IN ('CUSTOMER', 'RESTAURANT', 'RIDER', 'ADMIN')),
        name          VARCHAR(120) NOT NULL,
        email         VARCHAR(255) NOT NULL UNIQUE,
        password_hash VARCHAR(255) NOT NULL,
        lat           DOUBLE PRECISION,
        lng           DOUBLE PRECISION,
        created_at    TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE riders (
        actor_id      UUID PRIMARY KEY REFERENCES actors(id) ON DELETE CASCADE,
        capacity      INT NOT NULL DEFAULT 2 CHECK (capacity >= 1),
        active_orders INT NOT NULL DEFAULT 0 CHECK (active_orders >= 0 AND active_orders <= capacity)
);