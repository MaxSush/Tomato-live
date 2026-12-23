package com.tomato.live.payments.dto;

import java.math.BigDecimal;
import java.util.UUID;

public record PaymentWebhookData(
        UUID orderId,
        BigDecimal amount
)
{
}
