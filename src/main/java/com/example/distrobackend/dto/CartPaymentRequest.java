package com.example.distrobackend.dto;

import java.util.List;
import java.util.UUID;

public record CartPaymentRequest(
        List<UUID> orderIds,
        String phoneNumber,
        String idempotencyKey,
        String provider
) {}
