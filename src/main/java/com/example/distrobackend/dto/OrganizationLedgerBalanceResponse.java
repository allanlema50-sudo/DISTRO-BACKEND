package com.example.distrobackend.dto;

import java.math.BigDecimal;
import java.util.UUID;
import java.util.List;

public record OrganizationLedgerBalanceResponse(
        UUID organizationId,
        String currency,
        BigDecimal payableBalance,
        BigDecimal collected,
        BigDecimal platformFee,
        List<String> providerModes
) {}
