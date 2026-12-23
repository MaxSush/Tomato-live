package com.tomato.live.payments.dto;

public record PaymentWebhookPayload(
        String id,
        String type,
        PaymentWebhookData data
)
{
}
