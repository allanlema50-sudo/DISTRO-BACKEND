package com.example.distrobackend.service;

import com.example.distrobackend.Domain.entity.PayoutBeneficiary;
import com.example.distrobackend.Domain.enums.PaymentProvider;
import com.example.distrobackend.Domain.enums.PayoutBeneficiaryStatus;
import com.example.distrobackend.repository.PayoutBeneficiaryRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PayoutDestinationEligibilityServiceTest {
    @Mock PayoutBeneficiaryRepository beneficiaryRepository;
    @Mock PaystackPaymentService paystackPaymentService;
    @Mock DarajaB2cPayoutProvider darajaB2cPayoutProvider;
    @InjectMocks PayoutDestinationEligibilityService service;

    @Test
    void productCanBeListedWhenThereIsAnActiveDestinationForAnEnabledRail() {
        UUID organizationId = UUID.randomUUID();
        when(paystackPaymentService.transfersEnabled()).thenReturn(true);
        when(paystackPaymentService.mode()).thenReturn("TEST");
        when(beneficiaryRepository.findByOrganization_IdAndStatusAndCurrencyAndProviderAndProviderMode(
                organizationId, PayoutBeneficiaryStatus.ACTIVE, "KES", PaymentProvider.PAYSTACK, "TEST"))
                .thenReturn(Optional.of(new PayoutBeneficiary()));

        service.requireAnyEnabledDestination(organizationId);
    }

    @Test
    void paidOrderCannotUseTestDestinationForLiveCollection() {
        UUID organizationId = UUID.randomUUID();
        when(paystackPaymentService.transfersEnabled()).thenReturn(true);
        when(paystackPaymentService.mode()).thenReturn("LIVE");
        assertThatThrownBy(() -> service.requireDestination(organizationId, PaymentProvider.PAYSTACK, "TEST"))
                .isInstanceOf(com.example.distrobackend.Exception.ApiException.class)
                .hasMessageContaining("selected collection provider and mode");
    }

    @Test
    void noEnabledActiveDestinationBlocksPublication() {
        UUID organizationId = UUID.randomUUID();
        when(paystackPaymentService.transfersEnabled()).thenReturn(false);
        when(darajaB2cPayoutProvider.enabled()).thenReturn(false);

        assertThatThrownBy(() -> service.requireAnyEnabledDestination(organizationId))
                .isInstanceOf(com.example.distrobackend.Exception.ApiException.class)
                .hasMessageContaining("before publishing or offering products");
    }
}
