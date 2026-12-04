package com.example.distrobackend.dto;

import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public record CreatePayoutBeneficiaryRequest(
        @NotBlank @Size(max = 30) String method,
        @NotBlank @Size(max = 150) String accountName,
        @NotBlank @Pattern(regexp = "KES", flags = Pattern.Flag.CASE_INSENSITIVE) String currency,
        @Size(max = 30) String mobileNumber,
        @Size(max = 40) String accountNumber,
        @Size(max = 30) String bankCode,
        @Size(max = 150) String email,
        @AssertTrue(message = "Confirm the payout destination details before submitting")
        boolean detailsConfirmed,
        @Size(max = 20) String provider
) {
    /** Backward-compatible PAYSTACK default for clients built against the prior request contract. */
    public CreatePayoutBeneficiaryRequest(String method, String accountName, String currency,
                                          String mobileNumber, String accountNumber, String bankCode,
                                          String email, boolean detailsConfirmed) {
        this(method, accountName, currency, mobileNumber, accountNumber, bankCode, email,
                detailsConfirmed, "PAYSTACK");
    }
}
