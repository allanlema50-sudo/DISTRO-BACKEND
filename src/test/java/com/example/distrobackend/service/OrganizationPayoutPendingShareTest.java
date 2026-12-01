package com.example.distrobackend.service;

import com.example.distrobackend.Domain.entity.Organization;
import com.example.distrobackend.Domain.enums.UserRole;
import com.example.distrobackend.Exception.ApiException;
import com.example.distrobackend.dto.RecordOrganizationPayoutRequest;
import com.example.distrobackend.repository.OrganizationPayoutRepository;
import com.example.distrobackend.repository.OrganizationRepository;
import com.example.distrobackend.repository.UserRepository;
import com.example.distrobackend.security.AuthenticatedUser;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class OrganizationPayoutPendingShareTest {
    @Test
    void payoutRefusesWhenOnlyTheClearedPayableBalanceIsZero() {
        OrganizationPayoutRepository payouts = mock(OrganizationPayoutRepository.class);
        OrganizationRepository organizations = mock(OrganizationRepository.class);
        FinancialLedgerService ledger = mock(FinancialLedgerService.class);
        OrganizationPayoutService service = new OrganizationPayoutService(
                payouts, organizations, mock(UserRepository.class), ledger);
        UUID organizationId = UUID.randomUUID();
        Organization organization = new Organization();
        organization.setId(organizationId);
        when(organizations.findByIdForUpdate(organizationId)).thenReturn(Optional.of(organization));
        when(payouts.findByIdempotencyKey("key-1")).thenReturn(Optional.empty());
        when(ledger.payableBalance(organizationId, "KES")).thenReturn(new BigDecimal("0.00"));

        AuthenticatedUser actor = new AuthenticatedUser(
                UUID.randomUUID(), UserRole.SUPER_ADMIN, null, null, Instant.now().plusSeconds(60));
        ApiException error = assertThrows(ApiException.class, () -> service.record(
                actor,
                new RecordOrganizationPayoutRequest(
                        organizationId, new BigDecimal("7760.00"), "KES", "TEST-BANK", "key-1"),
                null));

        assertTrue(error.getMessage().contains("no payable balance"));
        verify(ledger, never()).recordOrganizationPayout(
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any());
    }
}
