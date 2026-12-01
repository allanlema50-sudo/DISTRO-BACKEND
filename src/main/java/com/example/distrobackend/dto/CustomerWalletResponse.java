package com.example.distrobackend.dto;

import java.math.BigDecimal;

public record CustomerWalletResponse(
        String currency,
        BigDecimal collected,
        BigDecimal platformFee,
        BigDecimal distributorPayable
) {}
