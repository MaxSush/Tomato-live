package com.tomato.live.payments.repository;

import com.tomato.live.payments.entity.PaymentWebhookEvent;
import org.springframework.data.jpa.repository.JpaRepository;

public interface PaymentWebhookEventRepository extends JpaRepository<PaymentWebhookEvent, String>
{
}
