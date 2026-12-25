package com.tomato.live.orders.repository;

import com.tomato.live.orders.entity.Order;
import com.tomato.live.orders.entity.OrderStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface OrderRepository extends JpaRepository<Order, UUID>
{

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT o FROM Order o WHERE o.id = :id")
    Optional<Order> findByIdForUpdate(@Param("id") UUID id);

    @Query(value = """
            SELECT o.id
            FROM orders o
            WHERE o.status = 'READY'
              AND o.rider_id IS NULL
              AND NOT EXISTS (
                  SELECT 1 FROM dispatch_offers d
                  WHERE d.order_id = o.id AND d.status = 'PENDING'
              )
            ORDER BY o.updated_at ASC
            LIMIT 100
            FOR UPDATE OF o SKIP LOCKED
            """, nativeQuery = true)
    List<UUID> findStrandedReadyOrderIdsForUpdateSkipLocked();

    @Query("SELECT o FROM Order o WHERE o.riderId IS NOT NULL AND o.status IN :statuses")
    List<Order> findActiveAssignedOrders(@Param("statuses") Collection<OrderStatus> statuses);

    @Query("SELECT o FROM Order o WHERE o.riderId IN :riderIds AND o.status IN :statuses")
    List<Order> findActiveAssignedOrdersByRiderIds(
            @Param("riderIds") Collection<UUID> riderIds,
            @Param("statuses") Collection<OrderStatus> statuses
    );

}
