package com.tomato.live.payments.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "app.payments")
public record PaymentProperties(
        String webhookSecret,
        long webhookToleranceSeconds
)
{
}
