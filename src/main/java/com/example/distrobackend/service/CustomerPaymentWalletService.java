package com.example.distrobackend.service;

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
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.LinkedHashSet;
import java.util.UUID;

/**
 * Customer money is collected by MyDistro. A gross credit that was posted
 * straight to a distributor is reduced by the goods fee, once, so both
 * wallets show the same remainder.
 */
@Service
@RequiredArgsConstructor
public class CustomerPaymentWalletService {
    private final FinancialLedgerService financialLedgerService;
    private final PaymentRepository paymentRepository;
    private final OrderRepository orderRepository;
    private final CommissionRuleService commissionRuleService;

    @Transactional
    public CustomerWalletResponse settleAndSummarize(UUID organizationId) {
        settleOutstandingFees(organizationId);
        return summarize(organizationId);
    }

    @Transactional
    public void settleOutstandingFees(UUID organizationId) {
        for (LedgerJournal capture : financialLedgerService.customerPaymentCaptures()) {
            Organization beneficiary = payableBeneficiary(capture);
            if (beneficiary == null) {
                continue;
            }
            if (organizationId != null && !organizationId.equals(beneficiary.getId())) {
                continue;
            }
            if (financialLedgerService.goodsFeeSettled(capture.getSourceId())) {
                continue;
            }
            Payment payment = paymentRepository.findByIdWithOwnership(capture.getSourceId()).orElse(null);
            if (payment == null || payment.getOrder() == null) {
                continue;
            }
            Order order = payment.getOrder();
            BigDecimal goods = scale(order.getSubtotalAmount() != null ? order.getSubtotalAmount() : payment.getAmount());
            if (goods == null || goods.signum() <= 0) {
                continue;
            }
            CommissionRuleService.CommissionDecision decision = commissionRuleService.resolve(
                    order.getOrganization().getType(), capture.getCurrency(),
                    payment.getConfirmedAt() == null ? order.getCreatedAt() : payment.getConfirmedAt());
            BigDecimal fee = decision.calculate(goods, BigDecimal.ZERO).commission();
            BigDecimal credited = payableCredit(capture);
            if (fee.compareTo(credited) > 0) {
                fee = credited;
            }
            if (fee.signum() <= 0) {
                continue;
            }
            financialLedgerService.settleGoodsFeeFromPayable(
                    payment.getId(), beneficiary, fee, capture.getCurrency(),
                    capture.getProvider(), capture.getProviderMode(), capture.isSimulated());
            if (order.getPlatformFeeAmount() == null) {
                order.setPlatformFeeRatePercent(decision.ratePercent());
                order.setPlatformFeeRuleId(decision.ruleId());
                order.setPlatformFeeAmount(fee);
                orderRepository.save(order);
            }
        }
    }

    @Transactional(readOnly = true)
    public CustomerWalletResponse summarize(UUID organizationId) {
        BigDecimal collected = BigDecimal.ZERO;
        BigDecimal platformFee = BigDecimal.ZERO;
        String currency = "KES";
        java.util.Set<String> providerModes = new LinkedHashSet<>();
        for (LedgerJournal capture : financialLedgerService.customerPaymentCaptures()) {
            Organization beneficiary = payableBeneficiary(capture);
            if (beneficiary == null) {
                continue;
            }
            if (organizationId != null && !organizationId.equals(beneficiary.getId())) {
                continue;
            }
            if (capture.getCurrency() != null) {
                currency = capture.getCurrency();
            }
            providerModes.add(capture.getProviderMode() == null ? "UNKNOWN" : capture.getProviderMode());
            collected = collected.add(amount(capture, LedgerAccountType.ORGANIZATION_PAYABLE, LedgerEntryDirection.CREDIT));
        }
        for (LedgerJournal cleared : financialLedgerService.customerShareClearances()) {
            Organization beneficiary = payableBeneficiary(cleared);
            if (beneficiary == null) {
                continue;
            }
            if (organizationId != null && !organizationId.equals(beneficiary.getId())) {
                continue;
            }
            if (cleared.getCurrency() != null) {
                currency = cleared.getCurrency();
            }
            collected = collected.add(amount(cleared, LedgerAccountType.ORGANIZATION_PAYABLE, LedgerEntryDirection.CREDIT));
        }
        for (LedgerJournal feeJournal : financialLedgerService.customerGoodsFeeJournals()) {
            Organization beneficiary = payableBeneficiary(feeJournal);
            if (organizationId != null && (beneficiary == null || !organizationId.equals(beneficiary.getId()))) {
                continue;
            }
            platformFee = platformFee.add(amount(feeJournal, LedgerAccountType.ORGANIZATION_PAYABLE, LedgerEntryDirection.DEBIT));
        }
        BigDecimal distributorPayable = collected.subtract(platformFee);
        if (distributorPayable.signum() < 0) {
            distributorPayable = BigDecimal.ZERO;
        }
        return new CustomerWalletResponse(currency, collected, platformFee, distributorPayable,
                providerModes.stream().sorted().toList());
    }

    private static Organization payableBeneficiary(LedgerJournal journal) {
        if (journal.getEntries() == null) {
            return null;
        }
        for (LedgerEntry entry : journal.getEntries()) {
            if (entry.getAccount() != null
                    && entry.getAccount().getAccountType() == LedgerAccountType.ORGANIZATION_PAYABLE
                    && entry.getAccount().getOrganization() != null) {
                return entry.getAccount().getOrganization();
            }
        }
        return null;
    }

    private static BigDecimal amount(LedgerJournal journal, LedgerAccountType type, LedgerEntryDirection direction) {
        if (journal.getEntries() == null) {
            return BigDecimal.ZERO;
        }
        return journal.getEntries().stream()
                .filter(entry -> entry.getAccount() != null
                        && entry.getAccount().getAccountType() == type
                        && entry.getDirection() == direction)
                .map(LedgerEntry::getAmount)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private static BigDecimal payableCredit(LedgerJournal journal) {
        return amount(journal, LedgerAccountType.ORGANIZATION_PAYABLE, LedgerEntryDirection.CREDIT);
    }

    private static BigDecimal scale(BigDecimal amount) {
        return amount == null ? null : amount.setScale(2, RoundingMode.HALF_UP);
    }
}
