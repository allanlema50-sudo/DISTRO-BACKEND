package com.example.distrobackend.repository;

import com.example.distrobackend.Domain.entity.CustomerOrderProviderCharge;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

public interface CustomerOrderProviderChargeRepository extends JpaRepository<CustomerOrderProviderCharge, UUID> {
    boolean existsByPayment_Id(UUID paymentId);
}
