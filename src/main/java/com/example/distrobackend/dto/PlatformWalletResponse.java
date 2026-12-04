package com.example.distrobackend.dto;

import java.math.BigDecimal;

/**
 * Posted ledger totals. Collected is money received by the provider.
 * Distributor and manufacturer amounts are what each side is still owed.
 * Platform revenue is MyDistro's earned commission and fees. Held delivery
 * is customer delivery money that has not been released yet.
 */
public record PlatformWalletResponse(
        String currency,
        BigDecimal collected,
        BigDecimal distributorPayable,
        BigDecimal manufacturerPayable,
        BigDecimal platformRevenue,
        BigDecimal heldForDelivery
) {}
