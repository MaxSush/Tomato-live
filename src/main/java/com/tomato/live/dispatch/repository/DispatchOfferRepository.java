package com.tomato.live.dispatch.repository;

import com.tomato.live.dispatch.entity.DispatchOffer;
import com.tomato.live.dispatch.entity.OfferStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

public interface DispatchOfferRepository extends JpaRepository<DispatchOffer, UUID>
{
    boolean existsByOrderIdAndStatus(UUID orderId, OfferStatus status);

    @Query("SELECT d.riderId FROM DispatchOffer d WHERE d.orderId = :orderId")
    Set<UUID> findRiderIdsByOrderId(@Param("orderId") UUID orderId);

    @Query("""
            SELECT d FROM DispatchOffer d
            WHERE d.riderId = :riderId
              AND d.status = :status
              AND d.expiresAt > :now
            ORDER BY d.createdAt ASC
            """)
    List<DispatchOffer> findActiveOffersForRider(
            @Param("riderId") UUID riderId,
            @Param("status") OfferStatus status,
            @Param("now") Instant now
    );

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT d FROM DispatchOffer d WHERE d.id = :id")
    Optional<DispatchOffer> findByIdForUpdate(@Param("id") UUID id);
}
