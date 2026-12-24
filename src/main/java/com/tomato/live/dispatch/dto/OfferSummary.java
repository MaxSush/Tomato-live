package com.tomato.live.dispatch.dto;

import java.util.UUID;

public record OfferSummary(
        UUID offerId,
        UUID orderId
) {
}
