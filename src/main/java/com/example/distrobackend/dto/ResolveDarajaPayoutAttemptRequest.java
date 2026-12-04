package com.example.distrobackend.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public record ResolveDarajaPayoutAttemptRequest(
        @NotBlank @Pattern(regexp = "CONFIRMED_PAID|CONFIRMED_NOT_PAID") String outcome,
        @NotBlank @Size(max = 120) String evidenceReference,
        @NotBlank @Size(max = 500) String note,
        boolean confirmedNoFundsMoved
) {}
