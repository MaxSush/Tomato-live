package com.tomato.live.payments.dto;

public record PaymentWebhookResponse(
        boolean received,
        boolean duplicate,
        String eventId
)
{
}
