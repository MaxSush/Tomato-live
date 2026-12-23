package com.tomato.live.orders.service;

import com.tomato.live.auth.entity.Actor;
import com.tomato.live.orders.entity.IdempotencyKey;
import com.tomato.live.orders.entity.IdempotencyKeyId;
import com.tomato.live.auth.entity.Role;
import com.tomato.live.auth.repository.ActorRepository;
import com.tomato.live.auth.security.ActorPrincipal;
import com.tomato.live.common.error.ApiException;
import com.tomato.live.orders.dto.CreateOrderRequest;
import com.tomato.live.orders.dto.OrderItemDto;
import com.tomato.live.orders.dto.OrderResponse;
import com.tomato.live.orders.entity.Order;
import com.tomato.live.orders.repository.IdempotencyKeyRepository;
import com.tomato.live.orders.repository.OrderRepository;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

@Service
public class OrderService {

    private final OrderRepository orderRepository;
    private final IdempotencyKeyRepository idempotencyKeyRepository;
    private final ActorRepository actorRepository;
    private final TransactionTemplate transactionTemplate;
    private final JsonMapper jsonMapper;

    public OrderService(OrderRepository orderRepository, IdempotencyKeyRepository idempotencyKeyRepository, ActorRepository actorRepository, TransactionTemplate transactionTemplate, JsonMapper jsonMapper) {
        this.orderRepository = orderRepository;
        this.idempotencyKeyRepository = idempotencyKeyRepository;
        this.actorRepository = actorRepository;
        this.transactionTemplate = transactionTemplate;
        this.jsonMapper = jsonMapper;
    }

    public OrderResponse createOrder(UUID customerId, String rawIdempotencyKey, CreateOrderRequest request)
    {
        String key = validateIdempotencyKey(rawIdempotencyKey);
        List<OrderItemDto> normalizedItems = normalizeItems(request.items());
        String requestHash = hashRequest(request.restaurantId(), normalizedItems, request.dropoffLat(), request.dropoffLng());
        IdempotencyKeyId keyId = new IdempotencyKeyId(key, customerId);

        Optional<IdempotencyKey> existing = idempotencyKeyRepository.findById(keyId);
        if (existing.isPresent()) {
            return resolveExisting(existing.get(), requestHash);
        }

        try {
            return Objects.requireNonNull(transactionTemplate.execute(
                    status -> createOrderInTransaction(customerId, keyId, requestHash, request, normalizedItems)
            ));
        }
        catch (DataIntegrityViolationException ex) {
            // Another concurrent request with the same (idempotency_key, customer_id) committed first.
            Optional<IdempotencyKey> winner = idempotencyKeyRepository.findById(keyId);
            if (winner.isPresent()) {
                return resolveExisting(winner.get(), requestHash);
            }
            throw ex;
        }
    }

    @Transactional(readOnly = true)
    public OrderResponse getOrder(UUID orderId, ActorPrincipal principal)
    {
        Order order = orderRepository.findById(orderId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found"));

        if (!canAccessOrder(order, principal)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "You do not have permission to view this order");
        }

        return toResponse(order);
    }

    private boolean canAccessOrder(Order order, ActorPrincipal principal) {
        if (principal.role() == Role.ADMIN) {
            return true;
        }
        UUID actorId = principal.actorId();
        return order.getCustomerId().equals(actorId)
                || order.getRestaurantId().equals(actorId)
                || (order.getRiderId() != null && order.getRiderId().equals(actorId));
    }

    private OrderResponse createOrderInTransaction(UUID customerId, IdempotencyKeyId keyId, String requestHash, CreateOrderRequest request, List<OrderItemDto> normalizedItems) {
        Actor customer = actorRepository.findById(customerId)
                .filter(a -> a.getRole() == Role.CUSTOMER)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "CUSTOMER_NOT_FOUND", "Customer not found"));
        Actor restaurant = actorRepository.findById(request.restaurantId())
                .filter(a -> a.getRole() == Role.RESTAURANT)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "RESTAURANT_NOT_FOUND", "Restaurant not found"));
        if (restaurant.getLat() == null || restaurant.getLng() == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "MISSING_RESTAURANT_LOCATION", "Restaurant location is not configured");
        }

        if ((request.dropoffLat() == null) != (request.dropoffLng() == null)) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_DROPOFF_LOCATION",
                    "Both dropoff_lat and dropoff_lng must be provided together"
            );
        }

        Double dropoffLat = (request.dropoffLat() != null) ? request.dropoffLat() : customer.getLat();
        Double dropoffLng = (request.dropoffLng() != null) ? request.dropoffLng() : customer.getLng();
        if (dropoffLat == null || dropoffLng == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "MISSING_DROPOFF_LOCATION", "dropoff lat and dropoff lng are required");
        }

        BigDecimal total = normalizedItems.stream()
                .map(item -> item.unitPrice().multiply(BigDecimal.valueOf(item.quantity())))
                .reduce(BigDecimal.ZERO, BigDecimal::add)
                .setScale(2, RoundingMode.HALF_UP);

        String itemsJson = jsonMapper.writeValueAsString(normalizedItems);

        Order savedOrder = orderRepository.saveAndFlush(new Order(
                customerId,
                restaurant.getId(),
                total,
                itemsJson,
                restaurant.getLat(),
                restaurant.getLng(),
                dropoffLat,
                dropoffLng
        ));

        OrderResponse response = toResponse(savedOrder, normalizedItems);
        String responseJson = jsonMapper.writeValueAsString(response);

        idempotencyKeyRepository.saveAndFlush(new IdempotencyKey(
                keyId,
                requestHash,
                savedOrder.getId(),
                responseJson
        ));

        return response;
    }

    private OrderResponse toResponse(Order order) {
        List<OrderItemDto> items = List.of(jsonMapper.readValue(order.getItemsJson(), OrderItemDto[].class));
        return toResponse(order, items);
    }

    private OrderResponse toResponse(Order order, List<OrderItemDto> items) {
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

    private OrderResponse resolveExisting(IdempotencyKey existing, String requestHash) {
        if (!existing.getRequestHash().equals(requestHash)) {
            throw new ApiException(
                    HttpStatus.CONFLICT,
                    "IDEMPOTENCY_KEY_REUSED",
                    "Idempotency-Key was already used with a different request payload"
            );
        }
        return jsonMapper.readValue(existing.getResponseJson(), OrderResponse.class);
    }

    private String hashRequest(UUID restaurantId, List<OrderItemDto> items, Double dropoffLat, Double dropoffLng) {
        StringBuilder canonical = new StringBuilder();
        canonical.append(restaurantId).append('|')
                .append(dropoffLat).append('|')
                .append(dropoffLng);
        for (OrderItemDto item : items) {
            canonical.append('|')
                    .append(item.name()).append(':')
                    .append(item.quantity()).append(':')
                    .append(item.unitPrice().toPlainString());
        }

        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(canonical.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", ex);
        }
    }

    private List<OrderItemDto> normalizeItems(List<OrderItemDto> items) {
        return items.stream()
                .map(i -> new OrderItemDto(
                        i.name().trim(),
                        i.quantity(),
                        i.unitPrice().setScale(2, RoundingMode.HALF_UP)
                ))
                .toList();
    }

    private String validateIdempotencyKey(String rawKey) {
        String key = (rawKey != null) ? rawKey.trim() : "";
        if (key.isEmpty() || key.length() > 255) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_IDEMPOTENCY_KEY",
                    "Idempotency-Key header must not be blank and must be at most 255 characters"
            );
        }
        return key;
    }
}
