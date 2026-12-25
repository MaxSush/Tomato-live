package com.tomato.live.tracking.service;

import com.tomato.live.auth.entity.Role;
import com.tomato.live.auth.security.ActorPrincipal;
import com.tomato.live.common.error.ApiException;
import com.tomato.live.locations.dto.RiderLocationSnapshot;
import com.tomato.live.locations.service.LocationService;
import com.tomato.live.orders.entity.Order;
import com.tomato.live.orders.entity.OrderStatus;
import com.tomato.live.orders.repository.OrderRepository;
import com.tomato.live.tracking.config.TrackingProperties;
import com.tomato.live.tracking.dto.TrackingEvent;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.listener.PatternTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

@Service
public class TrackingSseService {

    private static final Logger log = LoggerFactory.getLogger(TrackingSseService.class);
    private static final int MAX_PENDING_FRAMES = 128;
    private static final PatternTopic TRACKING_PATTERN_TOPIC =
            PatternTopic.of(TrackingPublisher.CHANNEL_PREFIX + "*");

    private final OrderRepository orderRepository;
    private final LocationService locationService;
    private final EtaService etaService;
    private final TrackingPublisher trackingPublisher;
    private final RedisMessageListenerContainer listenerContainer;
    private final JsonMapper jsonMapper;
    private final long keepaliveIntervalSeconds;

    private final ConcurrentHashMap<UUID, Set<OrderSubscriber>> subscribersByOrder = new ConcurrentHashMap<>();
    private final ScheduledExecutorService heartbeatScheduler;
    private final ExecutorService keepaliveExecutor;
    private final MessageListener patternListener = this::onPatternMessage;

    public TrackingSseService(
            OrderRepository orderRepository,
            LocationService locationService,
            EtaService etaService,
            TrackingPublisher trackingPublisher,
            RedisMessageListenerContainer listenerContainer,
            JsonMapper jsonMapper,
            TrackingProperties properties)
    {
        this.orderRepository = orderRepository;
        this.locationService = locationService;
        this.etaService = etaService;
        this.trackingPublisher = trackingPublisher;
        this.listenerContainer = listenerContainer;
        this.jsonMapper = jsonMapper;
        this.keepaliveIntervalSeconds = properties.effectiveKeepaliveSeconds();
        this.heartbeatScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "sse-keepalive-timer");
            t.setDaemon(true);
            return t;
        });
        this.keepaliveExecutor = Executors.newVirtualThreadPerTaskExecutor();
    }

    @PostConstruct
    void registerPatternSubscription() {
        // Single startup PSUBSCRIBE — zero per-client SUBSCRIBE/UNSUBSCRIBE churn or async subscribe race
        listenerContainer.addMessageListener(patternListener, TRACKING_PATTERN_TOPIC);
    }

    @PreDestroy
    void shutdown() {
        listenerContainer.removeMessageListener(patternListener, TRACKING_PATTERN_TOPIC);
        heartbeatScheduler.shutdownNow();
        keepaliveExecutor.shutdownNow();
    }

    public SseEmitter subscribe(UUID orderId, ActorPrincipal principal)
    {
        // 1. Validate existence and ownership BEFORE opening the SSE stream
        //    so 404/403 return our unified JSON ApiErrorResponse.
        Order order = orderRepository.findById(orderId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found"));

        verifyAuthorized(order, principal);

        // No server-side timeout; lifecycle ends on terminal order status or client disconnect
        SseEmitter emitter = new SseEmitter(0L);

        // Fast-path if already terminal before registering
        if (isTerminal(order.getStatus())) {
            sendTerminalSnapshotAndComplete(emitter, buildInitialSnapshot(order));
            return emitter;
        }

        // 2. Register local subscriber BEFORE re-reading fresh state so zero events are dropped mid-handshake
        OrderSubscriber subscriber = new OrderSubscriber(orderId, emitter);
        addSubscriber(orderId, subscriber);

        emitter.onCompletion(subscriber::close);
        emitter.onTimeout(() -> {
            subscriber.close();
            emitter.complete();
        });
        emitter.onError(ex -> subscriber.close());

        // 3. Re-check latest DB order + snapshot after registration so a mid-handshake terminal transition cannot hang
        Order freshOrder = orderRepository.findById(orderId).orElse(order);
        TrackingEvent initialSnapshot = buildInitialSnapshot(freshOrder);

        boolean stillOpen = subscriber.sendSnapshotAndFlushPending(
                jsonMapper.writeValueAsString(initialSnapshot),
                initialSnapshot.status(),
                isTerminal(initialSnapshot.status())
        );

        // 4. Schedule periodic ': keepalive' comments on virtual threads to avoid slow-client head-of-line blocking
        if (stillOpen) {
            ScheduledFuture<?> future = heartbeatScheduler.scheduleAtFixedRate(
                    () -> {
                        if (!keepaliveExecutor.isShutdown()) {
                            keepaliveExecutor.execute(subscriber::sendKeepalive);
                        }
                    },
                    keepaliveIntervalSeconds,
                    keepaliveIntervalSeconds,
                    TimeUnit.SECONDS
            );
            subscriber.attachHeartbeat(future);
        }

        return emitter;
    }

    private void onPatternMessage(Message message, byte[] pattern) {
        String channel = new String(message.getChannel(), StandardCharsets.UTF_8);
        if (!channel.startsWith(TrackingPublisher.CHANNEL_PREFIX)) {
            return;
        }

        UUID orderId;
        try {
            orderId = UUID.fromString(channel.substring(TrackingPublisher.CHANNEL_PREFIX.length()));
        } catch (IllegalArgumentException ex) {
            return;
        }

        Set<OrderSubscriber> subscribers = subscribersByOrder.get(orderId);
        if (subscribers == null || subscribers.isEmpty()) {
            return;
        }

        String payload = new String(message.getBody(), StandardCharsets.UTF_8);
        String eventName = "update";
        OrderStatus status = null;
        boolean terminal = false;
        try {
            TrackingEvent parsed = jsonMapper.readValue(payload, TrackingEvent.class);
            if (parsed.eventType() != null && !parsed.eventType().isBlank()) {
                eventName = parsed.eventType();
            }
            status = parsed.status();
            terminal = isTerminal(status);
        } catch (Exception ex) {
            log.debug("Forwarding unparsed tracking payload for order {}: {}", orderId, ex.getMessage());
        }

        for (OrderSubscriber subscriber : subscribers) {
            subscriber.deliver(eventName, payload, status, terminal);
        }
    }

    private void addSubscriber(UUID orderId, OrderSubscriber subscriber) {
        subscribersByOrder.compute(orderId, (id, existing) -> {
            Set<OrderSubscriber> set = existing != null ? existing : ConcurrentHashMap.newKeySet();
            set.add(subscriber);
            return set;
        });
    }

    private void removeSubscriber(UUID orderId, OrderSubscriber subscriber) {
        subscribersByOrder.computeIfPresent(orderId, (id, existing) -> {
            existing.remove(subscriber);
            return existing.isEmpty() ? null : existing;
        });
    }

    private void sendTerminalSnapshotAndComplete(SseEmitter emitter, TrackingEvent snapshot) {
        try {
            emitter.send(SseEmitter.event()
                    .name("snapshot")
                    .data(jsonMapper.writeValueAsString(snapshot)));
            emitter.complete();
        } catch (IOException ex) {
            emitter.completeWithError(ex);
        }
    }

    private boolean isTerminal(OrderStatus status) {
        return status == OrderStatus.DELIVERED || status == OrderStatus.CANCELLED;
    }

    private int statusRank(OrderStatus status) {
        if (status == null) {
            return -1;
        }
        return switch (status) {
            case PLACED -> 0;
            case ACCEPTED -> 1;
            case READY -> 2;
            case PICKED_UP -> 3;
            case DELIVERED, CANCELLED -> 4;
        };
    }

    private TrackingEvent buildInitialSnapshot(Order order) {
        Optional<TrackingEvent> cached = trackingPublisher.getCachedSnapshot(order.getId());
        if (cached.isPresent()
                && cached.get().status() == order.getStatus()
                && Objects.equals(cached.get().riderId(), order.getRiderId())) {
            TrackingEvent snapshot = cached.get();
            return new TrackingEvent(
                    "snapshot",
                    snapshot.orderId(),
                    snapshot.status(),
                    snapshot.riderId(),
                    snapshot.riderLat(),
                    snapshot.riderLng(),
                    snapshot.etaSeconds(),
                    snapshot.timestamp()
            );
        }
        Optional<RiderLocationSnapshot> riderLoc = order.getRiderId() != null
                ? locationService.getRiderLocation(order.getRiderId())
                : Optional.empty();
        Double riderLat = riderLoc.map(RiderLocationSnapshot::lat).orElse(null);
        Double riderLng = riderLoc.map(RiderLocationSnapshot::lng).orElse(null);

        Long etaSeconds = etaService.computeEtaSeconds(
                order.getStatus(),
                order.getPickupLat(),
                order.getPickupLng(),
                order.getDropoffLat(),
                order.getDropoffLng(),
                riderLat,
                riderLng
        );

        return new TrackingEvent(
                "snapshot",
                order.getId(),
                order.getStatus(),
                order.getRiderId(),
                riderLat,
                riderLng,
                etaSeconds,
                Instant.now()
        );
    }

    private void verifyAuthorized(Order order, ActorPrincipal principal) {
        if (principal.role() == Role.ADMIN) {
            return;
        }
        boolean isOwnerCustomer = principal.role() == Role.CUSTOMER
                && order.getCustomerId().equals(principal.actorId());
        boolean isOwnerRestaurant = principal.role() == Role.RESTAURANT
                && order.getRestaurantId().equals(principal.actorId());
        boolean isAssignedRider = principal.role() == Role.RIDER
                && order.getRiderId() != null
                && order.getRiderId().equals(principal.actorId());

        if (!isOwnerCustomer && !isOwnerRestaurant && !isAssignedRider) {
            throw new ApiException(
                    HttpStatus.FORBIDDEN,
                    "FORBIDDEN",
                    "You do not have permission to track this order"
            );
        }
    }

    private record PendingFrame(String eventName, String payload, OrderStatus status, boolean terminal) {}

    private final class OrderSubscriber {
        private final UUID orderId;
        private final SseEmitter emitter;
        private final ReentrantLock sendLock = new ReentrantLock();
        private final AtomicBoolean closed = new AtomicBoolean(false);
        private final Deque<PendingFrame> pendingBeforeSnapshot = new ArrayDeque<>();
        private boolean snapshotSent = false;
        private volatile ScheduledFuture<?> heartbeatFuture;

        private OrderSubscriber(UUID orderId, SseEmitter emitter) {
            this.orderId = orderId;
            this.emitter = emitter;
        }

        void attachHeartbeat(ScheduledFuture<?> future) {
            this.heartbeatFuture = future;
            if (closed.get()) {
                future.cancel(false);
            }
        }

        boolean sendSnapshotAndFlushPending(String snapshotPayload, OrderStatus snapshotStatus, boolean snapshotTerminal) {
            sendLock.lock();
            try {
                if (closed.get()) {
                    return false;
                }
                emitter.send(SseEmitter.event().name("snapshot").data(snapshotPayload));
                snapshotSent = true;

                if (snapshotTerminal) {
                    pendingBeforeSnapshot.clear();
                    close();
                    emitter.complete();
                    return false;
                }

                int snapshotRank = statusRank(snapshotStatus);
                while (!pendingBeforeSnapshot.isEmpty()) {
                    PendingFrame frame = pendingBeforeSnapshot.poll();
                    // Drop stale pre-snapshot frames so status never regresses (e.g., PICKED_UP -> READY)
                    if (frame.status() != null && statusRank(frame.status()) < snapshotRank) {
                        continue;
                    }
                    emitter.send(SseEmitter.event().name(frame.eventName()).data(frame.payload()));
                    if (frame.terminal()) {
                        pendingBeforeSnapshot.clear();
                        close();
                        emitter.complete();
                        return false;
                    }
                }
                return true;
            } catch (IOException | IllegalStateException ex) {
                pendingBeforeSnapshot.clear();
                close();
                emitter.complete();
                return false;
            } finally {
                sendLock.unlock();
            }
        }

        void deliver(String eventName, String payload, OrderStatus status, boolean terminal) {
            if (closed.get()) {
                return;
            }
            sendLock.lock();
            try {
                if (closed.get()) {
                    return;
                }
                if (!snapshotSent) {
                    if (pendingBeforeSnapshot.size() >= MAX_PENDING_FRAMES && !pendingBeforeSnapshot.isEmpty()) {
                        PendingFrame oldest = pendingBeforeSnapshot.peekFirst();
                        if (oldest != null && !oldest.terminal()) {
                            pendingBeforeSnapshot.pollFirst();
                        }
                    }
                    pendingBeforeSnapshot.addLast(new PendingFrame(eventName, payload, status, terminal));
                    return;
                }
                emitter.send(SseEmitter.event().name(eventName).data(payload));
                if (terminal) {
                    close();
                    emitter.complete();
                }
            } catch (IOException | IllegalStateException ex) {
                close();
                emitter.complete();
            } finally {
                sendLock.unlock();
            }
        }

        void sendKeepalive() {
            if (closed.get() || !sendLock.tryLock()) {
                return;
            }
            try {
                if (closed.get() || !snapshotSent) {
                    return;
                }
                emitter.send(SseEmitter.event().comment("keepalive"));
            } catch (IOException | IllegalStateException ex) {
                close();
                emitter.complete();
            } finally {
                sendLock.unlock();
            }
        }

        void close() {
            if (closed.compareAndSet(false, true)) {
                ScheduledFuture<?> future = this.heartbeatFuture;
                if (future != null) {
                    future.cancel(false);
                }
                removeSubscriber(orderId, this);
            }
        }
    }

}
