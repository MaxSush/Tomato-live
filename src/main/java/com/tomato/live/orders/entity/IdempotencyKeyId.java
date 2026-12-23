package com.tomato.live.orders.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Embeddable;

import java.io.Serializable;
import java.util.Objects;
import java.util.UUID;

@Embeddable
public class IdempotencyKeyId implements Serializable {

    @Column(name = "idempotency_key", nullable = false, length = 255)
    private String idempotencyKey;

    @Column(name = "customer_id", nullable = false)
    private UUID customerId;

    protected IdempotencyKeyId() {}

    public IdempotencyKeyId(String idempotencyKey, UUID customerId) {
        this.idempotencyKey = idempotencyKey;
        this.customerId = customerId;
    }

    public String getIdempotencyKey() { return idempotencyKey; }
    public UUID getCustomerId() { return customerId; }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof IdempotencyKeyId that)) return false;
        return Objects.equals(idempotencyKey, that.idempotencyKey)
                && Objects.equals(customerId, that.customerId);
    }

    @Override
    public int hashCode() {
        return Objects.hash(idempotencyKey, customerId);
    }

}
