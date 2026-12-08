package com.example.distrobackend.dto;

import com.example.distrobackend.repository.AdminPaymentActivityRepository.ActivityRow;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

public record AdminPaymentActivityItem(
        UUID transactionId,
        String transactionType,
        String provider,
        String providerMode,
        String status,
        String method,
        BigDecimal amount,
        String currency,
        String providerReference,
        OffsetDateTime initiatedAt,
        OffsetDateTime confirmedAt,
        UUID organizationId,
        String organizationName,
        String initiatorEmail,
        String contextReference,
        boolean demo,
        BigDecimal allocatedGross,
        BigDecimal providerFees,
        String providerFeeStatus,
        BigDecimal commission,
        BigDecimal supplierPayable,
        long settlementCount,
        String settlementStatuses,
        long refundCount,
        BigDecimal refundedAmount,
        String refundStatuses,
        long disputeCount,
        long openDisputeCount) {

    public static AdminPaymentActivityItem from(ActivityRow row) {
        return new AdminPaymentActivityItem(row.getTransactionId(), row.getTransactionType(), row.getProvider(),
                row.getProviderMode(), row.getStatus(), row.getMethod(), row.getAmount(), row.getCurrency(),
                row.getProviderReference(), offset(row.getInitiatedAt()), offset(row.getConfirmedAt()),
                row.getOrganizationId(), row.getOrganizationName(), row.getInitiatorEmail(), row.getContextReference(),
                Boolean.TRUE.equals(row.getDemo()), row.getAllocatedGross(), row.getProviderFees(),
                row.getProviderFeeStatus(), row.getCommission(), row.getSupplierPayable(), count(row.getSettlementCount()),
                row.getSettlementStatuses(), count(row.getRefundCount()), row.getRefundedAmount(), row.getRefundStatuses(),
                count(row.getDisputeCount()), count(row.getOpenDisputeCount()));
    }

    private static OffsetDateTime offset(Instant instant) {
        return instant == null ? null : instant.atOffset(ZoneOffset.UTC);
    }

    private static long count(Number value) {
        return value == null ? 0L : value.longValue();
    }
}
