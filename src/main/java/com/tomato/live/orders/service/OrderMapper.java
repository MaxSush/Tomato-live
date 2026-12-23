package com.tomato.live.orders.service;

import com.tomato.live.orders.dto.OrderItemDto;
import com.tomato.live.orders.dto.OrderResponse;
import com.tomato.live.orders.entity.Order;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

import java.math.RoundingMode;
import java.util.List;

@Component
public class OrderMapper {

    private final JsonMapper jsonMapper;

    public OrderMapper(JsonMapper jsonMapper) {
        this.jsonMapper = jsonMapper;
    }

    public OrderResponse toResponse(Order order) {
        List<OrderItemDto> items = List.of(jsonMapper.readValue(order.getItemsJson(), OrderItemDto[].class));
        return toResponse(order, items);
    }

    public OrderResponse toResponse(Order order, List<OrderItemDto> items) {
        return new OrderResponse(
                order.getId(),
                order.getCustomerId(),
                order.getRestaurantId(),
                order.getRiderId(),
                order.getStatus(),
                order.getPaymentStatus(),
                order.getTotal().setScale(2, RoundingMode.HALF_UP),
                items,
                order.getPickupLat(),
                order.getPickupLng(),
                order.getDropoffLat(),
                order.getDropoffLng(),
                order.getCreatedAt(),
                order.getUpdatedAt()
        );
    }

}
