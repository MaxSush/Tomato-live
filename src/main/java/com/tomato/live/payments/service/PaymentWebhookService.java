package com.tomato.live.payments.service;

import com.tomato.live.common.error.ApiException;
import com.tomato.live.orders.entity.Order;
import com.tomato.live.orders.repository.OrderRepository;
import com.tomato.live.payments.dto.PaymentWebhookData;
import com.tomato.live.payments.dto.PaymentWebhookPayload;
import com.tomato.live.payments.dto.PaymentWebhookResponse;
import com.tomato.live.payments.entity.PaymentWebhookEvent;
import com.tomato.live.payments.repository.PaymentWebhookEventRepository;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.util.Objects;
import java.util.UUID;

@Service
public class PaymentWebhookService {

    private static final String PAYMENT_SUCCEEDED_EVENT = "payment.succeeded";

    private final WebhookSignatureVerifier signatureVerifier;
    private final PaymentWebhookEventRepository webhookEventRepository;
    private final OrderRepository orderRepository;
    private final TransactionTemplate transactionTemplate;
    private final JsonMapper jsonMapper;


    public PaymentWebhookService(WebhookSignatureVerifier signatureVerifier, PaymentWebhookEventRepository webhookEventRepository, OrderRepository orderRepository, TransactionTemplate transactionTemplate, JsonMapper jsonMapper) {
        this.signatureVerifier = signatureVerifier;
        this.webhookEventRepository = webhookEventRepository;
        this.orderRepository = orderRepository;
        this.transactionTemplate = transactionTemplate;
        this.jsonMapper = jsonMapper;
    }

    public PaymentWebhookResponse handleWebhook(String signatureHeader, byte[] rawBody) {
        byte[] payloadBytes = rawBody != null ? rawBody : new byte[0];
        signatureVerifier.verify(signatureHeader, payloadBytes);

        PaymentWebhookPayload payload = parsePayload(payloadBytes);
        String eventId = requireNonBlank(payload.id(), "id is required");
        String eventType = requireNonBlank(payload.type(), "type is required");
        if (webhookEventRepository.existsById(eventId)) {
            return new PaymentWebhookResponse(true, true, eventId);
        }

        try {
            return Objects.requireNonNull(transactionTemplate.execute(
                    status -> processEventInTransaction(eventId, eventType, payload.data())
            ));
        } catch (DataIntegrityViolationException ex) {
            if (webhookEventRepository.existsById(eventId)) {
                return new PaymentWebhookResponse(true, true, eventId);
            }
            throw ex;
        }
    }

    private PaymentWebhookResponse processEventInTransaction(String eventId, String eventType, PaymentWebhookData data)
    {
        UUID orderId = (data != null) ? data.orderId() : null;

        if (PAYMENT_SUCCEEDED_EVENT.equals(eventType)) {
            if (data == null || data.orderId() == null || data.amount() == null) {
                throw new ApiException(
                        HttpStatus.BAD_REQUEST,
                        "INVALID_WEBHOOK_PAYLOAD",
                        "payment.succeeded event requires data.order_id and data.amount"
                );
            }

            Order order = orderRepository.findByIdForUpdate(data.orderId())
                    .orElseThrow(() -> new ApiException(
                            HttpStatus.NOT_FOUND,
                            "ORDER_NOT_FOUND",
                            "Order not found"
                    ));

            if (data.amount().compareTo(order.getTotal()) != 0) {
                throw new ApiException(
                        HttpStatus.BAD_REQUEST,
                        "PAYMENT_AMOUNT_MISMATCH",
                        "Webhook payment amount does not match order total"
                );
            }

            order.markPaymentSucceeded();
            orderRepository.save(order);
        }

        webhookEventRepository.saveAndFlush(new PaymentWebhookEvent(eventId, eventType, orderId));
        return new PaymentWebhookResponse(true, false, eventId);
    }

    private PaymentWebhookPayload parsePayload(byte[] rawBody) {
        if (rawBody.length == 0) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "MALFORMED_REQUEST_BODY", "Webhook body must not be empty");
        }
        try {
            return jsonMapper.readValue(rawBody, PaymentWebhookPayload.class);
        } catch (JacksonException ex) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "MALFORMED_REQUEST_BODY",
                    "Webhook payload is not valid JSON"
            );
        }
    }

    private String requireNonBlank(String value, String message) {
        if (value == null || value.isBlank()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_WEBHOOK_PAYLOAD", message);
        }
        return value.trim();
    }
}