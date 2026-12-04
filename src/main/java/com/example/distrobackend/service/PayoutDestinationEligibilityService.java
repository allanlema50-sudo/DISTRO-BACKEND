package com.example.distrobackend.service;

import com.example.distrobackend.Domain.enums.PaymentProvider;
import com.example.distrobackend.Domain.enums.PayoutBeneficiaryStatus;
import com.example.distrobackend.Exception.ApiException;
import com.example.distrobackend.Exception.ErrorCode;
import com.example.distrobackend.repository.PayoutBeneficiaryRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.UUID;

/** Enforces that published sellers can receive funds on an enabled, matching payout rail. */
@Service
@RequiredArgsConstructor
public class PayoutDestinationEligibilityService {
    private final PayoutBeneficiaryRepository beneficiaryRepository;
    private final PaystackPaymentService paystackPaymentService;
    private final DarajaB2cPayoutProvider darajaB2cPayoutProvider;

    @Value("${mpesa.mode:TEST}")
    private String mpesaMode;

    public void requireAnyEnabledDestination(UUID organizationId) {
        boolean paystackReady = paystackPaymentService.transfersEnabled()
                && has(organizationId, PaymentProvider.PAYSTACK, paystackPaymentService.mode());
        boolean darajaReady = darajaB2cPayoutProvider.enabled()
                && has(organizationId, PaymentProvider.DARAJA, darajaB2cPayoutProvider.mode());
        if (!paystackReady && !darajaReady) {
            throw new ApiException(ErrorCode.CONFLICT,
                    "Add and activate a payout destination for an enabled provider before publishing or offering products");
        }
    }

    public void requireDestination(UUID organizationId, PaymentProvider provider, String providerMode) {
        boolean railEnabled = switch (provider) {
            case PAYSTACK -> paystackPaymentService.transfersEnabled()
                    && paystackPaymentService.mode().equalsIgnoreCase(providerMode);
            case DARAJA -> darajaB2cPayoutProvider.enabled()
                    && darajaB2cPayoutProvider.mode().equalsIgnoreCase(providerMode);
            default -> false;
        };
        if (!railEnabled || !has(organizationId, provider, providerMode)) {
            throw new ApiException(ErrorCode.CONFLICT,
                    "Every seller must have an active payout destination for the selected collection provider and mode");
        }
    }

    public String modeFor(PaymentProvider provider) {
        return switch (provider) {
            case PAYSTACK -> paystackPaymentService.mode();
            case DARAJA -> "LIVE".equalsIgnoreCase(mpesaMode) ? "LIVE" : "TEST";
            default -> "UNKNOWN";
        };
    }

    private boolean has(UUID organizationId, PaymentProvider provider, String mode) {
        return organizationId != null && beneficiaryRepository
                .findByOrganization_IdAndStatusAndCurrencyAndProviderAndProviderMode(
                        organizationId, PayoutBeneficiaryStatus.ACTIVE, "KES", provider, mode)
                .isPresent();
    }
}
