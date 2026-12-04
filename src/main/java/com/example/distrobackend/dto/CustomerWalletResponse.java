package com.example.distrobackend.dto;

import java.math.BigDecimal;
import java.util.List;

public record CustomerWalletResponse(
        String currency,
        BigDecimal collected,
        BigDecimal platformFee,
        BigDecimal distributorPayable,
        List<String> providerModes
) {}
