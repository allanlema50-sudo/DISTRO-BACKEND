package com.example.distrobackend.repository;

import com.example.distrobackend.Domain.entity.CustomerOrderShare;
import com.example.distrobackend.Domain.enums.CustomerShareStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.UUID;

public interface CustomerOrderShareRepository extends JpaRepository<CustomerOrderShare, UUID> {
    List<CustomerOrderShare> findByOrder_Id(UUID orderId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select share from CustomerOrderShare share join fetch share.order left join fetch share.organization "
            + "where share.id = :id")
    java.util.Optional<CustomerOrderShare> findByIdForUpdate(@Param("id") UUID id);

    @Query("""
            select share from CustomerOrderShare share
            join fetch share.order
            left join fetch share.organization
            where share.status = :status
            """)
    List<CustomerOrderShare> findByStatusWithOrder(@Param("status") CustomerShareStatus status);
}
