package com.example.distrobackend.service;

import com.example.distrobackend.Domain.entity.LedgerAccount;
import com.example.distrobackend.Domain.entity.LedgerEntry;
import com.example.distrobackend.Domain.entity.LedgerJournal;
import com.example.distrobackend.Domain.entity.Order;
import com.example.distrobackend.Domain.entity.Organization;
import com.example.distrobackend.Domain.entity.Payment;
import com.example.distrobackend.Domain.enums.LedgerAccountType;
import com.example.distrobackend.Domain.enums.LedgerEntryDirection;
import com.example.distrobackend.dto.CustomerWalletResponse;
import com.example.distrobackend.repository.OrderRepository;
import com.example.distrobackend.repository.PaymentRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class CustomerPaymentWalletServiceTest {
    @Mock private FinancialLedgerService ledger;
    @Mock private PaymentRepository payments;
    @Mock private OrderRepository orders;
    @Mock private CommissionRuleService commissionRules;

    private CustomerPaymentWalletService service;

    @BeforeEach
    void setUp() {
        service = new CustomerPaymentWalletService(ledger, payments, orders, commissionRules);
        org.mockito.Mockito.lenient().when(commissionRules.resolve(any(), any(), any())).thenReturn(
                new CommissionRuleService.CommissionDecision(UUID.randomUUID(),
                        new BigDecimal("3.00"), BigDecimal.ZERO, "KES"));
    }

    @Test
    void takesThreePercentOfGoodsOffAFullDistributorCredit() {
        Organization distributor = organization();
        UUID paymentId = UUID.randomUUID();
        LedgerJournal capture = capture(paymentId, distributor, "14.00");
        Order order = new Order();
        order.setOrganization(distributor);
        order.setSubtotalAmount(new BigDecimal("10.00"));
        order.setDeliveryFee(new BigDecimal("4.00"));
        Payment payment = new Payment();
        payment.setId(paymentId);
        payment.setAmount(new BigDecimal("14.00"));
        payment.setOrder(order);
        payment.setConfirmedAt(java.time.OffsetDateTime.now());
        when(ledger.customerPaymentCaptures()).thenReturn(List.of(capture));
        when(ledger.goodsFeeSettled(paymentId)).thenReturn(false);
        when(payments.findByIdWithOwnership(paymentId)).thenReturn(Optional.of(payment));
        when(ledger.customerGoodsFeeJournals()).thenReturn(List.of(feeJournal(paymentId, distributor, "0.30")));

        CustomerWalletResponse wallet = service.settleAndSummarize(distributor.getId());

        verify(ledger).settleGoodsFeeFromPayable(paymentId, distributor, new BigDecimal("0.30"), "KES",
                capture.getProvider(), capture.getProviderMode(), capture.isSimulated());
        verify(orders).save(order);
        assertThat(order.getPlatformFeeAmount()).isEqualByComparingTo("0.30");
        assertThat(wallet.collected()).isEqualByComparingTo("14.00");
        assertThat(wallet.platformFee()).isEqualByComparingTo("0.30");
        assertThat(wallet.distributorPayable()).isEqualByComparingTo("13.70");
    }

    @Test
    void doesNotSettleTheSamePaymentTwice() {
        Organization distributor = organization();
        UUID paymentId = UUID.randomUUID();
        when(ledger.customerPaymentCaptures()).thenReturn(List.of(capture(paymentId, distributor, "14.00")));
        when(ledger.goodsFeeSettled(paymentId)).thenReturn(true);
        when(ledger.customerGoodsFeeJournals()).thenReturn(List.of());

        service.settleAndSummarize(distributor.getId());

        verify(ledger, never()).settleGoodsFeeFromPayable(org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any());
    }

    @Test
    void leavesAPlatformHoldUntouched() {
        LedgerJournal hold = new LedgerJournal();
        hold.setSourceId(UUID.randomUUID());
        hold.setCurrency("KES");
        hold.setEntries(List.of());
        when(ledger.customerPaymentCaptures()).thenReturn(List.of(hold));
        when(ledger.customerGoodsFeeJournals()).thenReturn(List.of());

        CustomerWalletResponse wallet = service.settleAndSummarize(null);

        verify(payments, never()).findByIdWithOwnership(org.mockito.ArgumentMatchers.any());
        assertThat(wallet.collected()).isEqualByComparingTo("0");
        assertThat(wallet.platformFee()).isEqualByComparingTo("0");
    }

    private static Organization organization() {
        Organization organization = new Organization();
        organization.setId(UUID.randomUUID());
        return organization;
    }

    private static LedgerJournal capture(UUID paymentId, Organization organization, String amount) {
        LedgerJournal journal = new LedgerJournal();
        journal.setSourceId(paymentId);
        journal.setCurrency("KES");
        journal.setEntries(List.of(payable(organization, LedgerEntryDirection.CREDIT, amount)));
        return journal;
    }

    private static LedgerJournal feeJournal(UUID paymentId, Organization organization, String amount) {
        LedgerJournal journal = new LedgerJournal();
        journal.setSourceId(paymentId);
        journal.setCurrency("KES");
        journal.setEntries(List.of(payable(organization, LedgerEntryDirection.DEBIT, amount)));
        return journal;
    }

    private static LedgerEntry payable(Organization organization, LedgerEntryDirection direction, String amount) {
        LedgerAccount account = new LedgerAccount();
        account.setAccountType(LedgerAccountType.ORGANIZATION_PAYABLE);
        account.setOrganization(organization);
        LedgerEntry entry = new LedgerEntry();
        entry.setAccount(account);
        entry.setDirection(direction);
        entry.setAmount(new BigDecimal(amount));
        return entry;
    }
}
