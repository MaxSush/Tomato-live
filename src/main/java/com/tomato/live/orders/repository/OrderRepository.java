package com.tomato.live.orders.repository;

import com.tomato.live.orders.entity.Order;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

public interface OrderRepository extends JpaRepository<Order, UUID>
{

}
