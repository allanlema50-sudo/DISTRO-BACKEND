package com.example.distrobackend.repository;

import com.example.distrobackend.Domain.entity.TripStop;
import com.example.distrobackend.Domain.enums.StopStatus;
import com.example.distrobackend.Domain.enums.TripStatus;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface TripStopRepository extends JpaRepository<TripStop, UUID> {
    Optional<TripStop> findFirstByOrder_IdAndStatusOrderBySequenceAsc(UUID orderId, StopStatus status);

    @Query("select s from TripStop s join fetch s.trip where s.order.id = :orderId")
    List<TripStop> findByOrderIdWithTrip(@Param("orderId") UUID orderId);

    @Query("""
            select s from TripStop s
            join fetch s.order o
            join fetch s.trip t
            left join fetch t.rider
            left join fetch t.vehicle
            where o.id in :orderIds
            """)
    List<TripStop> findByOrderIdInWithRider(@Param("orderIds") Collection<UUID> orderIds);

    boolean existsByOrder_Customer_IdAndTrip_Rider_IdAndTrip_StatusNot(
            UUID customerId, UUID riderId, TripStatus status);
}
