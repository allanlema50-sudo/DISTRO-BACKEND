package com.example.distrobackend.dto;

import com.example.distrobackend.repository.AdminPaymentActivityRepository.ActivityRow;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class AdminPaymentActivityItemTest {

    @Test
    void readsDatabaseTimestampsAndCountsForTheActivityList() {
        Instant initiated = Instant.parse("2026-12-03T13:05:19.875911Z");
        ActivityRow row = new ActivityRow() {
            @Override public UUID getTransactionId() { return UUID.fromString("250bb113-e6ae-42fc-bce3-549cc6f81b11"); }
            @Override public String getTransactionType() { return "MARKETPLACE_CHECKOUT"; }
            @Override public String getProvider() { return "PAYSTACK"; }
            @Override public String getProviderMode() { return "TEST"; }
            @Override public String getStatus() { return "SUCCESS"; }
            @Override public String getMethod() { return "CARD"; }
            @Override public BigDecimal getAmount() { return new BigDecimal("1500000.00"); }
            @Override public String getCurrency() { return "KES"; }
            @Override public String getProviderReference() { return "LF-CHK"; }
            @Override public Instant getInitiatedAt() { return initiated; }
            @Override public Instant getConfirmedAt() { return null; }
            @Override public UUID getOrganizationId() { return null; }
            @Override public String getOrganizationName() { return "Intra distros"; }
            @Override public String getInitiatorEmail() { return "buyer@example.com"; }
            @Override public String getContextReference() { return "CHK-1"; }
            @Override public Boolean getDemo() { return null; }
            @Override public BigDecimal getAllocatedGross() { return BigDecimal.ZERO; }
            @Override public BigDecimal getProviderFees() { return BigDecimal.ZERO; }
            @Override public String getProviderFeeStatus() { return "NOT_REPORTED"; }
            @Override public BigDecimal getCommission() { return new BigDecimal("45000.00"); }
            @Override public BigDecimal getSupplierPayable() { return new BigDecimal("1455000.00"); }
            @Override public Number getSettlementCount() { return BigInteger.ONE; }
            @Override public String getSettlementStatuses() { return "PENDING"; }
            @Override public Number getRefundCount() { return 0L; }
            @Override public BigDecimal getRefundedAmount() { return BigDecimal.ZERO; }
            @Override public String getRefundStatuses() { return null; }
            @Override public Number getDisputeCount() { return null; }
            @Override public Number getOpenDisputeCount() { return 0; }
        };

        AdminPaymentActivityItem item = AdminPaymentActivityItem.from(row);

        assertThat(item.initiatedAt()).isEqualTo(initiated.atOffset(ZoneOffset.UTC));
        assertThat(item.confirmedAt()).isNull();
        assertThat(item.demo()).isFalse();
        assertThat(item.settlementCount()).isEqualTo(1L);
        assertThat(item.disputeCount()).isZero();
    }
}
