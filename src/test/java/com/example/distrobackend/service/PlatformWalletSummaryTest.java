package com.example.distrobackend.service;

import com.example.distrobackend.dto.PlatformWalletResponse;
import com.example.distrobackend.repository.LedgerEntryRepository.AccountBalanceRow;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class PlatformWalletSummaryTest {

    @Test
    void splitsCollectedMoneyAcrossManufacturerDistributorAndMyDistro() {
        PlatformWalletResponse wallet = FinancialLedgerService.fromBalances("KES", List.of(
                row("PROVIDER_CLEARING", null, "-1500105.00"),
                row("PLATFORM_REVENUE", null, "45004.79"),
                row("PLATFORM_CLEARING", null, "6.00"),
                row("ORGANIZATION_PAYABLE", "MANUFACTURER", "1455000.00"),
                row("ORGANIZATION_PAYABLE", "DISTRIBUTOR", "94.21")
        ));

        assertThat(wallet.collected()).isEqualByComparingTo("1500105.00");
        assertThat(wallet.manufacturerPayable()).isEqualByComparingTo("1455000.00");
        assertThat(wallet.distributorPayable()).isEqualByComparingTo("94.21");
        assertThat(wallet.platformRevenue()).isEqualByComparingTo("45004.79");
        assertThat(wallet.heldForDelivery()).isEqualByComparingTo("6.00");
        assertThat(wallet.collected()).isEqualByComparingTo(
                wallet.manufacturerPayable()
                        .add(wallet.distributorPayable())
                        .add(wallet.platformRevenue())
                        .add(wallet.heldForDelivery()));
    }

    private static AccountBalanceRow row(String accountType, String organizationType, String balance) {
        return new AccountBalanceRow() {
            @Override
            public String getAccountType() {
                return accountType;
            }

            @Override
            public String getOrganizationType() {
                return organizationType;
            }

            @Override
            public BigDecimal getBalance() {
                return new BigDecimal(balance);
            }
        };
    }
}
