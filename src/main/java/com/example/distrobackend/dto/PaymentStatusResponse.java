package com.example.distrobackend.dto;

import com.example.distrobackend.Domain.enums.PaymentStatus;
import java.math.BigDecimal;
import java.util.UUID;

public record PaymentStatusResponse(
        UUID orderId,
        UUID paymentId,
        PaymentStatus status,
        BigDecimal amount,
        String mpesaReceiptNumber,
        String failureReason,
        String provider,
        String paymentReference,
        String authorizationUrl,
        String providerMode,
        BigDecimal providerFeeAmount,
        String providerFeeStatus
) {}
