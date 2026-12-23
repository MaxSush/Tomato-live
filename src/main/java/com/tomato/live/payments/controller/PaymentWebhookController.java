package com.tomato.live.payments.controller;

import com.tomato.live.payments.dto.PaymentWebhookResponse;
import com.tomato.live.payments.service.PaymentWebhookService;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/payments")
public class PaymentWebhookController {

    private final PaymentWebhookService webhookService;

    public PaymentWebhookController(PaymentWebhookService webhookService) {
        this.webhookService = webhookService;
    }

    @PostMapping("/webhook")
    public PaymentWebhookResponse receiveWebhook(
            @RequestHeader(value = "X-Signature", required = false) String signatureHeader,
            @RequestBody(required = false) byte[] rawBody)
    {
        return webhookService.handleWebhook(signatureHeader, rawBody);
    }

}
