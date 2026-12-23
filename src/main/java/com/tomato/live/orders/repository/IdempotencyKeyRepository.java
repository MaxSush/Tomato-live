package com.tomato.live.orders.repository;

import com.tomato.live.orders.entity.IdempotencyKey;
import com.tomato.live.orders.entity.IdempotencyKeyId;
import org.springframework.data.jpa.repository.JpaRepository;

public interface IdempotencyKeyRepository extends JpaRepository<IdempotencyKey, IdempotencyKeyId>
{
}
