package com.tomato.live.dispatch.dto;

import java.util.List;

public record RiderOffersResponse(
        List<OfferSummary> offers
) {
}
