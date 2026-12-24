package com.tomato.live.dispatch.dto;

import com.tomato.live.dispatch.entity.OfferStatus;
import com.tomato.live.orders.entity.OrderStatus;

import java.util.UUID;

public record AcceptOfferResponse(
        UUID offerId,
        UUID orderId,
        UUID riderId,
        OfferStatus offerStatus,
        OrderStatus orderStatus,
        int activeOrders,
        int capacity
) {
}
