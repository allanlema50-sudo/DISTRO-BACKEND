package com.example.distrobackend.service;

import com.example.distrobackend.Exception.ApiException;
import com.example.distrobackend.Exception.ErrorCode;
import com.example.distrobackend.dto.CustomerWalletResponse;
import com.example.distrobackend.dto.OrganizationLedgerBalanceResponse;
import com.example.distrobackend.repository.LedgerEntryRepository.CheckoutShareRow;
import com.example.distrobackend.security.AuthenticatedUser;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class OrganizationLedgerQueryService {

    private final CustomerPaymentWalletService customerPaymentWalletService;
    private final FinancialLedgerService financialLedgerService;

    @Transactional
    public OrganizationLedgerBalanceResponse balance(AuthenticatedUser actor, UUID organizationId, String currency) {
        if (actor == null || actor.role() == null) {
            throw new ApiException(ErrorCode.UNAUTHENTICATED);
        }
        UUID target = switch (actor.role()) {
            case SUPER_ADMIN -> {
                if (organizationId == null) {
                    throw new ApiException(ErrorCode.BAD_REQUEST, "organizationId is required");
                }
                yield organizationId;
            }
            case DISTRIBUTOR_ADMIN, DISTRIBUTOR_STAFF, MANUFACTURER_ADMIN, MANUFACTURER_STAFF -> {
                if (actor.organizationId() == null) {
                    throw new ApiException(ErrorCode.ACCESS_DENIED);
                }
                if (organizationId != null && !organizationId.equals(actor.organizationId())) {
                    throw new ApiException(ErrorCode.ACCESS_DENIED);
                }
                yield actor.organizationId();
            }
            default -> throw new ApiException(ErrorCode.ACCESS_DENIED);
        };
        CustomerWalletResponse wallet = customerPaymentWalletService.settleAndSummarize(target);
        String walletCurrency = wallet.currency() == null || wallet.currency().isBlank()
                ? "KES" : wallet.currency();
        CheckoutShareRow checkout = financialLedgerService.checkoutShare(target);
        BigDecimal supplier = checkout.getPayable() == null ? BigDecimal.ZERO : checkout.getPayable();
        BigDecimal commission = checkout.getCommission() == null ? BigDecimal.ZERO : checkout.getCommission();
        BigDecimal collected = wallet.collected().add(supplier).add(commission);
        BigDecimal fee = wallet.platformFee().add(commission);
        BigDecimal payable = financialLedgerService.payableBalance(target, walletCurrency);
        return new OrganizationLedgerBalanceResponse(target,
                currency == null || currency.isBlank() ? walletCurrency : currency,
                payable, collected, fee, wallet.providerModes());
    }
}
