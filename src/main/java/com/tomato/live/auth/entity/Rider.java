package com.tomato.live.auth.entity;

import jakarta.persistence.*;

import java.util.UUID;

@Entity
@Table(name = "riders")
public class Rider {

    @Id
    @Column(name = "actor_id")
    private UUID actorId;

    @Column(nullable = false)
    private int capacity;

    @Column(name = "active_orders", nullable = false)
    private int activeOrders;

    protected Rider() {}

    public Rider(UUID actorId, int capacity) {
        this.actorId = actorId;
        this.capacity = capacity;
        this.activeOrders = 0;
    }

    public void decrementActiveOrders() {
        if (this.activeOrders > 0) {
            this.activeOrders--;
        }
    }

    public UUID getActorId() {
        return actorId;
    }

    public int getCapacity() {
        return capacity;
    }

    public int getActiveOrders() {
        return activeOrders;
    }

    public void setActiveOrders(int activeOrders) {
        this.activeOrders = activeOrders;
    }
}
