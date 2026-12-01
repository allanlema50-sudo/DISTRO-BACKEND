package com.example.distrobackend.repository;

import com.example.distrobackend.Domain.entity.CustomerDeliveryIssue;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

public interface CustomerDeliveryIssueRepository extends JpaRepository<CustomerDeliveryIssue, UUID> {
    boolean existsByOrder_IdAndStatus(UUID orderId, String status);

    java.util.List<CustomerDeliveryIssue> findByOrder_IdAndStatus(UUID orderId, String status);

    java.util.List<CustomerDeliveryIssue> findByStatus(String status);
}
