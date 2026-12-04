package com.example.distrobackend.service;

import com.example.distrobackend.Domain.entity.*;
import com.example.distrobackend.Domain.enums.LedgerAccountType;
import com.example.distrobackend.Domain.enums.LedgerEntryDirection;
import com.example.distrobackend.Domain.enums.PaymentProvider;
import com.example.distrobackend.Domain.enums.UserRole;
import com.example.distrobackend.Exception.ApiException;
import com.example.distrobackend.Exception.ErrorCode;
import com.example.distrobackend.dto.LedgerJournalResponse;
import com.example.distrobackend.dto.PlatformWalletResponse;
import com.example.distrobackend.repository.LedgerEntryRepository.AccountBalanceRow;
import com.example.distrobackend.repository.LedgerEntryRepository.CheckoutShareRow;
import com.example.distrobackend.repository.LedgerAccountRepository;
import com.example.distrobackend.repository.LedgerEntryRepository;
import com.example.distrobackend.repository.LedgerJournalRepository;
import com.example.distrobackend.security.AuthenticatedUser;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.OffsetDateTime;
import java.util.Currency;
import java.util.Locale;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class FinancialLedgerService {
    private static final String CAPTURE_EVENT = "PAYMENT_CAPTURED";
    private static final String REFUND_EVENT = "PAYMENT_REFUNDED";
    private static final String REVERSAL_EVENT = "PAYMENT_REVERSED";
    private static final String PAYOUT_EVENT = "PAYOUT";
    static final String FEE_ACCRUED_EVENT = "PLATFORM_FEE_ACCRUED";
    static final String PURCHASE_ORDER_SETTLEMENT = "PURCHASE_ORDER_SETTLEMENT";
    static final String PURCHASE_ORDER_FEE = "PURCHASE_ORDER_FEE";
    static final String CUSTOMER_ORDER_PAYMENT = "CUSTOMER_ORDER_PAYMENT";
    static final String GOODS_FEE_SETTLED = "GOODS_FEE_SETTLED";

    private final LedgerAccountRepository accountRepository;
    private final LedgerJournalRepository journalRepository;
    private final LedgerEntryRepository entryRepository;
    private final CommissionRuleService commissionRuleService;

    @Transactional
    public FinancialBreakdown recordCapturedPayment(String sourceType, UUID sourceId,
                                                   Organization beneficiary, BigDecimal gross,
                                                   BigDecimal providerFee, String currency,
                                                   boolean simulated) {
        return recordCapturedPayment(sourceType, sourceId, beneficiary, gross, providerFee, currency,
                null, simulated ? "DEMO" : "UNKNOWN", simulated);
    }

    @Transactional
    public FinancialBreakdown recordCapturedPayment(String sourceType, UUID sourceId,
                                                   Organization beneficiary, BigDecimal gross,
                                                   BigDecimal providerFee, String currency,
                                                   PaymentProvider provider, String providerMode,
                                                   boolean simulated) {
        if (sourceType == null || sourceType.isBlank() || sourceId == null || beneficiary == null) {
            throw new ApiException(ErrorCode.BAD_REQUEST, "A payment ledger source and beneficiary are required");
        }
        if (gross == null || gross.signum() <= 0 || providerFee == null || providerFee.signum() < 0) {
            throw new ApiException(ErrorCode.BAD_REQUEST, "Payment amounts must be valid positive values");
        }
        String normalizedCurrency = normalizeCurrency(currency);
        int currencyScale;
        try {
            currencyScale = Currency.getInstance(normalizedCurrency).getDefaultFractionDigits();
        } catch (IllegalArgumentException ex) {
            throw new ApiException(ErrorCode.BAD_REQUEST, "currency must be a supported ISO 4217 currency code");
        }
        if (currencyScale < 0) {
            throw new ApiException(ErrorCode.BAD_REQUEST, "currency must have a defined minor-unit precision");
        }
        BigDecimal normalizedGross = requireCurrencyScale(gross, "gross", currencyScale);
        BigDecimal normalizedProviderFee = requireCurrencyScale(providerFee, "providerFee", currencyScale);
        LedgerJournal existing = journalRepository
                .findBySourceTypeAndSourceIdAndEventType(sourceType, sourceId, CAPTURE_EVENT).orElse(null);
        if (existing != null) {
            recordProviderFeeDeducted(sourceType, sourceId, normalizedProviderFee, normalizedCurrency,
                    provider, providerMode, simulated);
            return breakdownFromJournal(existing);
        }
        CommissionRuleService.CommissionDecision decision = commissionRuleService.resolve(
                beneficiary.getType(), normalizedCurrency, OffsetDateTime.now());
        FinancialBreakdown breakdown = decision.calculate(normalizedGross, normalizedProviderFee);
        LedgerAccount clearing = platformAccount(LedgerAccountType.PROVIDER_CLEARING, normalizedCurrency);
        LedgerAccount payable = organizationAccount(LedgerAccountType.ORGANIZATION_PAYABLE,
                normalizedCurrency, beneficiary);
        LedgerAccount revenue = platformAccount(LedgerAccountType.PLATFORM_REVENUE, normalizedCurrency);

        LedgerJournal journal = new LedgerJournal();
        journal.setSourceType(sourceType);
        journal.setSourceId(sourceId);
        journal.setEventType(CAPTURE_EVENT);
        journal.setCommissionRuleId(breakdown.commissionRuleId());
        journal.setCurrency(normalizedCurrency);
        journal.setDescription("Confirmed payment allocation for " + beneficiary.getName());
        journal.setProvider(provider);
        journal.setProviderMode(normalizeProviderMode(providerMode, provider, simulated));
        journal.setSimulated(simulated || provider == PaymentProvider.DEMO);
        addEntry(journal, clearing, LedgerEntryDirection.DEBIT, breakdown.gross(), normalizedCurrency,
                "Payment received by provider");
        addEntry(journal, payable, LedgerEntryDirection.CREDIT, breakdown.supplierAmount(), normalizedCurrency,
                "Amount payable to organization");
        addEntry(journal, revenue, LedgerEntryDirection.CREDIT, breakdown.commission(), normalizedCurrency,
                "LogiFlow commission");
        assertBalanced(journal);
        journalRepository.save(journal);
        recordProviderFeeDeducted(sourceType, sourceId, normalizedProviderFee, normalizedCurrency,
                provider, providerMode, simulated);
        return breakdown;
    }

    /** Records an actual provider-reported charge as LogiFlow's expense, never as a seller deduction. */
    @Transactional
    public void recordProviderFeeDeducted(String sourceType, UUID sourceId, BigDecimal providerFee,
                                          String currency, PaymentProvider provider, String providerMode,
                                          boolean simulated) {
        if (providerFee == null || providerFee.signum() <= 0) return;
        if (sourceType == null || sourceType.isBlank() || sourceId == null) {
            throw new ApiException(ErrorCode.BAD_REQUEST, "A provider-fee source is required");
        }
        String normalizedCurrency = normalizeCurrency(currency);
        BigDecimal amount = requireCurrencyScale(providerFee, "providerFee", currencyScale(normalizedCurrency));
        if (journalRepository.findBySourceTypeAndSourceIdAndEventType(
                sourceType, sourceId, "PROVIDER_FEE_DEDUCTED").isPresent()) return;
        LedgerAccount expense = platformAccount(LedgerAccountType.PAYMENT_PROCESSING_EXPENSE, normalizedCurrency);
        LedgerAccount clearing = platformAccount(LedgerAccountType.PROVIDER_CLEARING, normalizedCurrency);
        LedgerJournal feeJournal = new LedgerJournal();
        feeJournal.setSourceType(sourceType);
        feeJournal.setSourceId(sourceId);
        feeJournal.setEventType("PROVIDER_FEE_DEDUCTED");
        feeJournal.setCurrency(normalizedCurrency);
        feeJournal.setProvider(provider);
        feeJournal.setProviderMode(normalizeProviderMode(providerMode, provider, simulated));
        feeJournal.setSimulated(simulated || provider == PaymentProvider.DEMO);
        feeJournal.setDescription("Provider-reported processing fee borne by LogiFlow");
        addEntry(feeJournal, expense, LedgerEntryDirection.DEBIT, amount, normalizedCurrency,
                "Actual provider-reported processing fee");
        addEntry(feeJournal, clearing, LedgerEntryDirection.CREDIT, amount, normalizedCurrency,
                "Fee deducted by payment provider");
        assertBalanced(feeJournal);
        journalRepository.save(feeJournal);
    }

    @Transactional
    public void recordRefund(String sourceType, UUID sourceId) {
        if (journalRepository.findBySourceTypeAndSourceIdAndEventType(sourceType, sourceId, REFUND_EVENT).isPresent()
                || journalRepository.findBySourceTypeAndSourceIdAndEventType(sourceType, sourceId, REVERSAL_EVENT)
                        .isPresent()) {
            // A capture is reversed once, by either the refund or the reversal path.
            return;
        }
        LedgerJournal capture = journalRepository
                .findBySourceTypeAndSourceIdAndEventType(sourceType, sourceId, CAPTURE_EVENT)
                .orElse(null);
        if (capture == null) {
            // Pre-ledger CONFIRMED/RECONCILED payments have nothing to reverse in the books.
            return;
        }
        LedgerJournal reversal = new LedgerJournal();
        reversal.setSourceType(sourceType);
        reversal.setSourceId(sourceId);
        reversal.setEventType(REFUND_EVENT);
        reversal.setCurrency(capture.getCurrency());
        reversal.setDescription("Reversal of captured payment allocation");
        reversal.setProvider(capture.getProvider());
        reversal.setProviderMode(capture.getProviderMode());
        reversal.setSimulated(capture.isSimulated());
        for (LedgerEntry original : capture.getEntries()) {
            LedgerEntry entry = new LedgerEntry();
            entry.setAccount(original.getAccount());
            entry.setDirection(original.getDirection() == LedgerEntryDirection.CREDIT
                    ? LedgerEntryDirection.DEBIT : LedgerEntryDirection.CREDIT);
            entry.setAmount(original.getAmount());
            entry.setCurrency(original.getCurrency());
            entry.setDescription("Refund reversal: " + original.getDescription());
            reversal.addEntry(entry);
        }
        assertBalanced(reversal);
        journalRepository.save(reversal);
    }

    /**
     * Customer M-Pesa is collected on the platform till and owed in full to the
     * distributor. Checkout commission is not applied.
     */
    @Transactional
    public void recordCustomerOrderCapture(UUID paymentId, Organization beneficiary,
                                           BigDecimal gross, String currency) {
        recordCustomerOrderCapture(paymentId, beneficiary, gross, currency, null, "UNKNOWN", false);
    }

    @Transactional
    public void recordCustomerOrderCapture(UUID paymentId, Organization beneficiary, BigDecimal gross,
                                          String currency, PaymentProvider provider, String providerMode,
                                          boolean simulated) {
        recordFullAmountCapture(CUSTOMER_ORDER_PAYMENT, paymentId, beneficiary, gross, currency,
                provider, providerMode, simulated);
    }

    /**
     * Platform-collected money owed in full to the beneficiary, with no commission.
     * Used for customer M-Pesa orders and for direct purchase orders paid by STK push.
     * Bank transfers go straight to the manufacturer and never use this method.
     */
    @Transactional
    public void recordFullAmountCapture(String sourceType, UUID sourceId, Organization beneficiary,
                                        BigDecimal gross, String currency) {
        recordFullAmountCapture(sourceType, sourceId, beneficiary, gross, currency,
                null, "UNKNOWN", false);
    }

    @Transactional
    public void recordFullAmountCapture(String sourceType, UUID sourceId, Organization beneficiary,
                                        BigDecimal gross, String currency, PaymentProvider provider,
                                        String providerMode, boolean simulated) {
        if (sourceType == null || sourceType.isBlank() || sourceId == null || beneficiary == null) {
            throw new ApiException(ErrorCode.BAD_REQUEST, "A payment ledger source and beneficiary are required");
        }
        LedgerJournal existing = journalRepository
                .findBySourceTypeAndSourceIdAndEventType(sourceType, sourceId, CAPTURE_EVENT)
                .orElse(null);
        if (existing != null) {
            return;
        }
        String normalizedCurrency = normalizeCurrency(currency);
        BigDecimal normalizedGross = requireCurrencyScale(gross, "gross", currencyScale(normalizedCurrency));
        if (normalizedGross.signum() <= 0) {
            throw new ApiException(ErrorCode.BAD_REQUEST, "Payment amounts must be valid positive values");
        }
        LedgerAccount clearing = platformAccount(LedgerAccountType.PROVIDER_CLEARING, normalizedCurrency);
        LedgerAccount payable = organizationAccount(LedgerAccountType.ORGANIZATION_PAYABLE,
                normalizedCurrency, beneficiary);
        LedgerJournal journal = new LedgerJournal();
        journal.setSourceType(sourceType);
        journal.setSourceId(sourceId);
        journal.setEventType(CAPTURE_EVENT);
        journal.setCurrency(normalizedCurrency);
        journal.setProvider(provider);
        journal.setProviderMode(normalizeProviderMode(providerMode, provider, simulated));
        journal.setDescription("M-Pesa collected for " + beneficiary.getName());
        journal.setSimulated(simulated || provider == PaymentProvider.DEMO);
        addEntry(journal, clearing, LedgerEntryDirection.DEBIT, normalizedGross, normalizedCurrency,
                "Customer payment received by provider");
        addEntry(journal, payable, LedgerEntryDirection.CREDIT, normalizedGross, normalizedCurrency,
                "Amount payable to beneficiary");
        assertBalanced(journal);
        journalRepository.save(journal);
    }

    @Transactional(readOnly = true)
    public java.util.List<LedgerJournal> customerPaymentCaptures() {
        return journalRepository.findBySourceTypeAndEventType(CUSTOMER_ORDER_PAYMENT, CAPTURE_EVENT);
    }

    @Transactional(readOnly = true)
    public java.util.List<LedgerJournal> customerShareClearances() {
        return journalRepository.findBySourceTypeAndEventType("CUSTOMER_ORDER_SHARE", "SHARE_CLEARED");
    }

    @Transactional(readOnly = true)
    public java.util.List<LedgerJournal> customerGoodsFeeJournals() {
        return journalRepository.findBySourceTypeAndEventType(CUSTOMER_ORDER_PAYMENT, GOODS_FEE_SETTLED);
    }

    @Transactional(readOnly = true)
    public boolean goodsFeeSettled(UUID paymentId) {
        return paymentId != null && journalRepository.findBySourceTypeAndSourceIdAndEventType(
                CUSTOMER_ORDER_PAYMENT, paymentId, GOODS_FEE_SETTLED).isPresent();
    }

    /**
     * Moves a goods fee off a distributor payable that was credited the full
     * customer payment. A second call for the same payment is a no-op.
     */
    @Transactional
    public void settleGoodsFeeFromPayable(UUID paymentId, Organization organization,
                                          BigDecimal fee, String currency) {
        settleGoodsFeeFromPayable(paymentId, organization, fee, currency, null, "UNKNOWN", false);
    }

    @Transactional
    public void settleGoodsFeeFromPayable(UUID paymentId, Organization organization, BigDecimal fee,
                                          String currency, PaymentProvider provider, String providerMode,
                                          boolean simulated) {
        if (paymentId == null || organization == null || fee == null || fee.signum() <= 0) {
            return;
        }
        if (journalRepository.findBySourceTypeAndSourceIdAndEventType(
                CUSTOMER_ORDER_PAYMENT, paymentId, GOODS_FEE_SETTLED).isPresent()) {
            return;
        }
        String normalizedCurrency = normalizeCurrency(currency);
        BigDecimal normalizedFee = requireCurrencyScale(fee, "fee", currencyScale(normalizedCurrency));
        LedgerAccount payable = organizationAccount(LedgerAccountType.ORGANIZATION_PAYABLE,
                normalizedCurrency, organization);
        LedgerAccount revenue = platformAccount(LedgerAccountType.PLATFORM_REVENUE, normalizedCurrency);
        LedgerJournal journal = new LedgerJournal();
        journal.setSourceType(CUSTOMER_ORDER_PAYMENT);
        journal.setSourceId(paymentId);
        journal.setEventType(GOODS_FEE_SETTLED);
        journal.setCurrency(normalizedCurrency);
        journal.setProvider(provider);
        journal.setProviderMode(normalizeProviderMode(providerMode, provider, simulated));
        journal.setDescription("Goods fee settled to MyDistro");
        journal.setSimulated(simulated || provider == PaymentProvider.DEMO);
        addEntry(journal, payable, LedgerEntryDirection.DEBIT, normalizedFee, normalizedCurrency,
                "Goods fee deducted from distributor payable");
        addEntry(journal, revenue, LedgerEntryDirection.CREDIT, normalizedFee, normalizedCurrency,
                "MyDistro goods fee");
        assertBalanced(journal);
        journalRepository.save(journal);
    }

    /**
     * Accrues a platform fee as a receivable from the paying organization:
     * debit its fee receivable, credit platform revenue. The manufacturer's
     * payable is not touched. A second call for the same source is a no-op.
     */
    @Transactional
    public void accruePlatformFeeReceivable(String sourceType, UUID sourceId, Organization payer,
                                            BigDecimal fee, String currency, String description) {
        if (sourceType == null || sourceType.isBlank() || sourceId == null || payer == null) {
            throw new ApiException(ErrorCode.BAD_REQUEST, "A fee ledger source and paying organization are required");
        }
        if (journalRepository.findBySourceTypeAndSourceIdAndEventType(sourceType, sourceId, FEE_ACCRUED_EVENT)
                .isPresent()) {
            return;
        }
        String normalizedCurrency = normalizeCurrency(currency);
        BigDecimal normalizedFee = requireCurrencyScale(fee, "fee", currencyScale(normalizedCurrency));
        if (normalizedFee.signum() <= 0) {
            throw new ApiException(ErrorCode.BAD_REQUEST, "A platform fee to accrue must be positive");
        }
        LedgerAccount receivable = organizationAccount(LedgerAccountType.PLATFORM_FEE_RECEIVABLE,
                normalizedCurrency, payer);
        LedgerAccount revenue = platformAccount(LedgerAccountType.PLATFORM_REVENUE, normalizedCurrency);
        LedgerJournal journal = new LedgerJournal();
        journal.setSourceType(sourceType);
        journal.setSourceId(sourceId);
        journal.setEventType(FEE_ACCRUED_EVENT);
        journal.setCurrency(normalizedCurrency);
        journal.setDescription(description);
        journal.setSimulated(false);
        addEntry(journal, receivable, LedgerEntryDirection.DEBIT, normalizedFee, normalizedCurrency,
                "Platform fee receivable from " + payer.getName());
        addEntry(journal, revenue, LedgerEntryDirection.CREDIT, normalizedFee, normalizedCurrency,
                "Platform fee revenue");
        assertBalanced(journal);
        journalRepository.save(journal);
    }

    @Transactional(readOnly = true)
    public java.util.Optional<BigDecimal> capturedGross(String sourceType, UUID sourceId) {
        return journalRepository.findBySourceTypeAndSourceIdAndEventType(sourceType, sourceId, CAPTURE_EVENT)
                .map(journal -> amountFor(journal, LedgerAccountType.PROVIDER_CLEARING, LedgerEntryDirection.DEBIT));
    }

    /**
     * Flips the captured journal. A second call for the same source is a no-op.
     * Payments confirmed before ledger posting also no-op: there is nothing to reverse.
     */
    @Transactional
    public void reverseCapturedPayment(String sourceType, UUID sourceId) {
        if (sourceType == null || sourceType.isBlank() || sourceId == null) {
            throw new ApiException(ErrorCode.BAD_REQUEST, "A payment ledger source is required");
        }
        if (journalRepository.findBySourceTypeAndSourceIdAndEventType(sourceType, sourceId, REVERSAL_EVENT)
                .isPresent()
                || journalRepository.findBySourceTypeAndSourceIdAndEventType(sourceType, sourceId, REFUND_EVENT)
                        .isPresent()) {
            return;
        }
        LedgerJournal capture = journalRepository
                .findBySourceTypeAndSourceIdAndEventType(sourceType, sourceId, CAPTURE_EVENT)
                .orElse(null);
        if (capture == null) {
            return;
        }
        LedgerJournal reversal = new LedgerJournal();
        reversal.setSourceType(sourceType);
        reversal.setSourceId(sourceId);
        reversal.setEventType(REVERSAL_EVENT);
        reversal.setCurrency(capture.getCurrency());
        reversal.setCommissionRuleId(capture.getCommissionRuleId());
        reversal.setDescription("Reversal of captured payment");
        reversal.setSimulated(false);
        for (LedgerEntry entry : capture.getEntries()) {
            LedgerEntryDirection flipped = entry.getDirection() == LedgerEntryDirection.DEBIT
                    ? LedgerEntryDirection.CREDIT : LedgerEntryDirection.DEBIT;
            addEntry(reversal, entry.getAccount(), flipped, entry.getAmount(), entry.getCurrency(),
                    "Reversal: " + entry.getDescription());
        }
        assertBalanced(reversal);
        journalRepository.save(reversal);
    }

    @Transactional
    public void recordOrganizationPayout(UUID payoutId, Organization organization, BigDecimal amount,
                                         String currency, String bankReference) {
        LedgerJournal existing = journalRepository
                .findBySourceTypeAndSourceIdAndEventType("ORGANIZATION_PAYOUT", payoutId, PAYOUT_EVENT)
                .orElse(null);
        if (existing != null) {
            return;
        }
        String normalizedCurrency = normalizeCurrency(currency);
        BigDecimal normalizedAmount = requireCurrencyScale(amount, "amount", currencyScale(normalizedCurrency));
        if (normalizedAmount.signum() <= 0) {
            throw new ApiException(ErrorCode.BAD_REQUEST, "Payout amount must be positive");
        }
        LedgerAccount payable = organizationAccount(LedgerAccountType.ORGANIZATION_PAYABLE,
                normalizedCurrency, organization);
        LedgerAccount clearing = platformAccount(LedgerAccountType.PAYOUT_CLEARING, normalizedCurrency);
        LedgerJournal journal = new LedgerJournal();
        journal.setSourceType("ORGANIZATION_PAYOUT");
        journal.setSourceId(payoutId);
        journal.setEventType(PAYOUT_EVENT);
        journal.setCurrency(normalizedCurrency);
        journal.setDescription("Payout to " + organization.getName() + " reference " + bankReference);
        journal.setSimulated(false);
        addEntry(journal, payable, LedgerEntryDirection.DEBIT, normalizedAmount, normalizedCurrency,
                "Payable reduced by bank payout");
        addEntry(journal, clearing, LedgerEntryDirection.CREDIT, normalizedAmount, normalizedCurrency,
                "Payout clearing");
        assertBalanced(journal);
        journalRepository.save(journal);
    }

    @Transactional(readOnly = true)
    public PlatformWalletResponse platformWallet(AuthenticatedUser actor) {
        requirePlatformAdmin(actor);
        return fromBalances("KES", entryRepository.balancesByType("KES"));
    }

    @Transactional(readOnly = true)
    public CheckoutShareRow checkoutShare(UUID organizationId) {
        CheckoutShareRow share = entryRepository.checkoutShare(organizationId);
        if (share == null || share.getPayable() == null || share.getCommission() == null) {
            return new CheckoutShareRow() {
                @Override
                public BigDecimal getPayable() {
                    return BigDecimal.ZERO;
                }

                @Override
                public BigDecimal getCommission() {
                    return BigDecimal.ZERO;
                }
            };
        }
        return share;
    }

    static PlatformWalletResponse fromBalances(String currency, java.util.List<AccountBalanceRow> rows) {
        BigDecimal collected = BigDecimal.ZERO;
        BigDecimal distributor = BigDecimal.ZERO;
        BigDecimal manufacturer = BigDecimal.ZERO;
        BigDecimal revenue = BigDecimal.ZERO;
        BigDecimal held = BigDecimal.ZERO;
        for (AccountBalanceRow row : rows) {
            BigDecimal balance = row.getBalance() == null ? BigDecimal.ZERO : row.getBalance();
            String type = row.getAccountType() == null ? "" : row.getAccountType();
            switch (type) {
                case "PROVIDER_CLEARING" -> collected = collected.add(balance.negate());
                case "PLATFORM_REVENUE" -> revenue = revenue.add(balance);
                case "PLATFORM_CLEARING" -> held = held.add(balance);
                case "ORGANIZATION_PAYABLE" -> {
                    if ("MANUFACTURER".equals(row.getOrganizationType())) {
                        manufacturer = manufacturer.add(balance);
                    } else {
                        distributor = distributor.add(balance);
                    }
                }
                default -> {
                }
            }
        }
        return new PlatformWalletResponse(currency, money(collected), money(distributor),
                money(manufacturer), money(revenue), money(held));
    }

    private static BigDecimal money(BigDecimal amount) {
        return amount.setScale(2, RoundingMode.HALF_UP);
    }

    @Transactional(readOnly = true)
    public BigDecimal payableBalance(UUID organizationId, String currency) {
        String normalizedCurrency = normalizeCurrency(currency);
        BigDecimal balance = entryRepository.organizationPayableBalance(organizationId, normalizedCurrency);
        if (balance == null) {
            return BigDecimal.ZERO.setScale(currencyScale(normalizedCurrency), RoundingMode.HALF_UP);
        }
        return balance.setScale(currencyScale(normalizedCurrency), RoundingMode.HALF_UP);
    }

    @Transactional
    public void recordSupplierPayout(SupplierSettlement settlement) {
        int nextAttempt = 1;
        if (settlement != null && settlement.getId() != null) {
            nextAttempt = journalRepository.findBySourceTypeAndSourceIdOrderByCreatedAtAsc(
                            "SUPPLIER_SETTLEMENT", settlement.getId()).stream()
                    .map(LedgerJournal::getEventType)
                    .filter(event -> event.startsWith("PAYOUT_SETTLED_"))
                    .mapToInt(event -> Integer.parseInt(event.substring("PAYOUT_SETTLED_".length())))
                    .max().orElse(0) + 1;
        }
        recordSupplierPayout(settlement, nextAttempt,
                settlement == null ? null : settlement.getPayoutReference());
    }

    @Transactional
    public void recordSupplierPayout(SupplierSettlement settlement, int attemptNumber) {
        recordSupplierPayout(settlement, attemptNumber,
                settlement == null ? null : settlement.getPayoutReference());
    }

    @Transactional
    public void recordSupplierPayout(SupplierSettlement settlement, int attemptNumber, String providerReference) {
        if (settlement == null || settlement.getId() == null || settlement.getAmount() == null
                || settlement.getAmount().signum() <= 0 || settlement.getSupplierOrganization() == null
                || attemptNumber <= 0 || providerReference == null || providerReference.isBlank()) {
            throw new ApiException(ErrorCode.BAD_REQUEST,
                    "A valid supplier settlement and payout attempt are required for ledger posting");
        }
        String sourceType = "SUPPLIER_SETTLEMENT";
        String eventType = "PAYOUT_SETTLED_" + attemptNumber;
        if (journalRepository.findBySourceTypeAndSourceIdAndEventType(sourceType, settlement.getId(), eventType)
                .isPresent()) return;

        java.util.List<LedgerJournal> history = journalRepository
                .findBySourceTypeAndSourceIdOrderByCreatedAtAsc(sourceType, settlement.getId());
        if (history.stream().filter(journal -> journal.getEventType().startsWith("PAYOUT_SETTLED_"))
                .anyMatch(journal -> hasPayoutReference(journal, providerReference))) return;

        String currency = normalizeCurrency(settlement.getCurrency());
        LedgerAccount payable = organizationAccount(LedgerAccountType.ORGANIZATION_PAYABLE, currency,
                settlement.getSupplierOrganization());
        LedgerAccount clearing = platformAccount(LedgerAccountType.PROVIDER_CLEARING, currency);
        LedgerJournal payout = new LedgerJournal();
        payout.setSourceType(sourceType);
        payout.setSourceId(settlement.getId());
        payout.setEventType(eventType);
        payout.setProviderReference(providerReference);
        payout.setProvider(settlement.getProvider());
        payout.setProviderMode(settlement.getProviderMode() != null ? settlement.getProviderMode()
                : settlement.getSettlementBatch() == null ? "UNKNOWN"
                : settlement.getSettlementBatch().getProviderMode());
        payout.setCurrency(currency);
        payout.setDescription("Confirmed supplier payout " + safeReference(providerReference));
        payout.setSimulated(false);
        addEntry(payout, payable, LedgerEntryDirection.DEBIT, settlement.getAmount(), currency,
                "Supplier payable discharged by confirmed provider transfer");
        addEntry(payout, clearing, LedgerEntryDirection.CREDIT, settlement.getAmount(), currency,
                "Provider clearing balance paid to supplier");
        assertBalanced(payout);
        journalRepository.save(payout);
    }

    @Transactional
    public void recordSupplierPayoutReversal(SupplierSettlement settlement) {
        if (settlement == null || settlement.getId() == null || settlement.getPayoutReference() == null) {
            throw new ApiException(ErrorCode.BAD_REQUEST, "A supplier settlement is required for payout reversal");
        }
        java.util.List<LedgerJournal> history = journalRepository
                .findBySourceTypeAndSourceIdOrderByCreatedAtAsc("SUPPLIER_SETTLEMENT", settlement.getId());
        LedgerJournal payout = history.stream()
                .filter(journal -> journal.getEventType().startsWith("PAYOUT_SETTLED_"))
                .filter(journal -> hasPayoutReference(journal, settlement.getPayoutReference()))
                .findFirst().orElse(null);
        if (payout == null) return;
        int attemptNumber = Integer.parseInt(payout.getEventType().substring("PAYOUT_SETTLED_".length()));
        recordSupplierPayoutReversal(settlement, attemptNumber, settlement.getPayoutReference());
    }

    @Transactional
    public void recordSupplierPayoutReversal(SupplierSettlement settlement, int attemptNumber) {
        recordSupplierPayoutReversal(settlement, attemptNumber,
                settlement == null ? null : settlement.getPayoutReference());
    }

    @Transactional
    public void recordSupplierPayoutReversal(SupplierSettlement settlement, int attemptNumber,
                                             String providerReference) {
        if (settlement == null || settlement.getId() == null || attemptNumber <= 0
                || providerReference == null || providerReference.isBlank()) {
            throw new ApiException(ErrorCode.BAD_REQUEST, "A supplier settlement and payout attempt are required");
        }
        java.util.List<LedgerJournal> history = journalRepository
                .findBySourceTypeAndSourceIdOrderByCreatedAtAsc("SUPPLIER_SETTLEMENT", settlement.getId());
        LedgerJournal payout = journalRepository.findBySourceTypeAndSourceIdAndEventType(
                "SUPPLIER_SETTLEMENT", settlement.getId(), "PAYOUT_SETTLED_" + attemptNumber).orElse(null);
        if (payout == null) {
            payout = history.stream()
                    .filter(journal -> journal.getEventType().startsWith("PAYOUT_SETTLED_"))
                    .filter(journal -> hasPayoutReference(journal, providerReference))
                    .findFirst().orElse(null);
        }
        if (payout == null) return;
        String reversalEvent = payout.getEventType().replace("PAYOUT_SETTLED_", "PAYOUT_REVERSED_");
        if (history.stream().anyMatch(journal -> reversalEvent.equals(journal.getEventType()))) return;
        LedgerJournal reversal = new LedgerJournal();
        reversal.setSourceType("SUPPLIER_SETTLEMENT");
        reversal.setSourceId(settlement.getId());
        reversal.setEventType(reversalEvent);
        reversal.setProviderReference(providerReference);
        reversal.setProvider(payout.getProvider());
        reversal.setProviderMode(payout.getProviderMode());
        reversal.setCurrency(payout.getCurrency());
        reversal.setDescription("Reversal of confirmed supplier payout " + safeReference(providerReference));
        reversal.setSimulated(false);
        for (LedgerEntry original : payout.getEntries()) {
            addEntry(reversal, original.getAccount(),
                    original.getDirection() == LedgerEntryDirection.CREDIT
                            ? LedgerEntryDirection.DEBIT : LedgerEntryDirection.CREDIT,
                    original.getAmount(), original.getCurrency(), "Provider-reversed supplier payout");
        }
        assertBalanced(reversal);
        journalRepository.save(reversal);
    }

    private static boolean hasPayoutReference(LedgerJournal journal, String payoutReference) {
        if (payoutReference.equals(journal.getProviderReference())) return true;
        return journal.getProviderReference() == null
                && ("Confirmed supplier payout " + payoutReference).equals(journal.getDescription());
    }

    @Transactional(readOnly = true)
    public boolean hasOpenSupplierPayout(UUID settlementId) {
        java.util.List<LedgerJournal> history = journalRepository
                .findBySourceTypeAndSourceIdOrderByCreatedAtAsc("SUPPLIER_SETTLEMENT", settlementId);
        java.util.Set<String> reversedEvents = history.stream().map(LedgerJournal::getEventType)
                .filter(event -> event.startsWith("PAYOUT_REVERSED_"))
                .collect(java.util.stream.Collectors.toSet());
        return history.stream().map(LedgerJournal::getEventType)
                .filter(event -> event.startsWith("PAYOUT_SETTLED_"))
                .anyMatch(event -> !reversedEvents.contains(event.replace("PAYOUT_SETTLED_", "PAYOUT_REVERSED_")));
    }

    @Transactional(readOnly = true)
    public Page<LedgerJournalResponse> list(AuthenticatedUser actor, Pageable pageable) {
        requirePlatformAdmin(actor);
        return journalRepository.findAllDetailed(pageable).map(LedgerJournalResponse::from);
    }

    @Transactional(readOnly = true)
    public LedgerJournalResponse get(AuthenticatedUser actor, UUID journalId) {
        requirePlatformAdmin(actor);
        return journalRepository.findDetailedById(journalId)
                .map(LedgerJournalResponse::from)
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Ledger journal not found"));
    }

    /**
     * @return false when this payment was already posted, so the caller must not allocate it again
     */
    @Transactional
    public boolean recordCustomerOrderPlatformHold(UUID paymentId, BigDecimal gross, String currency) {
        return recordCustomerOrderPlatformHold(paymentId, gross, BigDecimal.ZERO, currency,
                null, "UNKNOWN", false);
    }

    @Transactional
    public boolean recordCustomerOrderPlatformHold(UUID paymentId, BigDecimal gross, BigDecimal providerFee,
                                                   String currency, PaymentProvider provider,
                                                   String providerMode, boolean simulated) {
        if (journalRepository.findBySourceTypeAndSourceIdAndEventType(
                CUSTOMER_ORDER_PAYMENT, paymentId, CAPTURE_EVENT).isPresent()) {
            recordProviderFeeDeducted(CUSTOMER_ORDER_PAYMENT, paymentId, providerFee,
                    currency, provider, providerMode, simulated);
            return false;
        }
        String normalizedCurrency = normalizeCurrency(currency);
        BigDecimal normalizedGross = requireCurrencyScale(gross, "gross", currencyScale(normalizedCurrency));
        BigDecimal normalizedProviderFee = requireCurrencyScale(providerFee, "providerFee", currencyScale(normalizedCurrency));
        LedgerAccount clearing = platformAccount(LedgerAccountType.PROVIDER_CLEARING, normalizedCurrency);
        LedgerAccount holding = platformAccount(LedgerAccountType.PLATFORM_CLEARING, normalizedCurrency);
        LedgerJournal journal = new LedgerJournal();
        journal.setSourceType(CUSTOMER_ORDER_PAYMENT);
        journal.setSourceId(paymentId);
        journal.setEventType(CAPTURE_EVENT);
        journal.setCurrency(normalizedCurrency);
        journal.setDescription("Customer payment held for reconciliation");
        journal.setProvider(provider);
        journal.setProviderMode(normalizeProviderMode(providerMode, provider, simulated));
        journal.setSimulated(simulated || provider == PaymentProvider.DEMO);
        addEntry(journal, clearing, LedgerEntryDirection.DEBIT, normalizedGross, normalizedCurrency,
                "Customer payment received by provider");
        addEntry(journal, holding, LedgerEntryDirection.CREDIT, normalizedGross, normalizedCurrency,
                "Held until seller shares clear");
        assertBalanced(journal);
        journalRepository.save(journal);
        recordProviderFeeDeducted(CUSTOMER_ORDER_PAYMENT, paymentId, normalizedProviderFee, normalizedCurrency,
                provider, providerMode, simulated);
        return true;
    }

    @Transactional
    public void recordCustomerOrderPlatformFee(UUID orderId, BigDecimal fee, String currency) {
        recordCustomerOrderPlatformFee(orderId, fee, currency, null, null, "UNKNOWN", false);
    }

    @Transactional
    public void recordCustomerOrderPlatformFee(UUID orderId, BigDecimal fee, String currency, UUID ruleId,
                                              PaymentProvider provider, String providerMode, boolean simulated) {
        if (journalRepository.findBySourceTypeAndSourceIdAndEventType(
                "CUSTOMER_ORDER_SHARE", orderId, "PLATFORM_FEE").isPresent()) {
            return;
        }
        String normalizedCurrency = normalizeCurrency(currency);
        BigDecimal normalizedFee = requireCurrencyScale(fee, "fee", currencyScale(normalizedCurrency));
        if (normalizedFee.signum() <= 0) {
            return;
        }
        LedgerAccount holding = platformAccount(LedgerAccountType.PLATFORM_CLEARING, normalizedCurrency);
        LedgerAccount revenue = platformAccount(LedgerAccountType.PLATFORM_REVENUE, normalizedCurrency);
        LedgerJournal journal = new LedgerJournal();
        journal.setSourceType("CUSTOMER_ORDER_SHARE");
        journal.setSourceId(orderId);
        journal.setEventType("PLATFORM_FEE");
        journal.setCommissionRuleId(ruleId);
        journal.setCurrency(normalizedCurrency);
        journal.setDescription("Customer order platform fee");
        journal.setProvider(provider);
        journal.setProviderMode(normalizeProviderMode(providerMode, provider, simulated));
        journal.setSimulated(simulated || provider == PaymentProvider.DEMO);
        addEntry(journal, holding, LedgerEntryDirection.DEBIT, normalizedFee, normalizedCurrency,
                "Platform fee moved out of held customer funds");
        addEntry(journal, revenue, LedgerEntryDirection.CREDIT, normalizedFee, normalizedCurrency,
                "Platform fee on customer goods");
        assertBalanced(journal);
        journalRepository.save(journal);
    }

    @Transactional
    public void recordCustomerOrderShareCleared(UUID shareId, Organization organization,
                                                BigDecimal amount, String currency) {
        recordCustomerOrderShareCleared(shareId, organization, amount, currency, null, "UNKNOWN", false);
    }

    @Transactional
    public void recordCustomerOrderShareCleared(UUID shareId, Organization organization, BigDecimal amount,
                                                String currency, PaymentProvider provider, String providerMode,
                                                boolean simulated) {
        if (organization == null) {
            throw new ApiException(ErrorCode.BAD_REQUEST, "A goods share needs a distributor");
        }
        postShareRelease(shareId, "SHARE_CLEARED", organization, amount, currency, false,
                provider, providerMode, simulated);
    }

    @Transactional
    public void recordCustomerOrderDeliveryCleared(UUID shareId, Organization organization,
                                                   BigDecimal amount, String currency) {
        recordCustomerOrderDeliveryCleared(shareId, organization, amount, currency, null, "UNKNOWN", false);
    }

    @Transactional
    public void recordCustomerOrderDeliveryCleared(UUID shareId, Organization organization, BigDecimal amount,
                                                   String currency, PaymentProvider provider, String providerMode,
                                                   boolean simulated) {
        postShareRelease(shareId, "DELIVERY_FEE_CLEARED", organization, amount, currency, true,
                provider, providerMode, simulated);
    }

    private void postShareRelease(UUID shareId, String event, Organization organization,
                                  BigDecimal amount, String currency, boolean deliveryToPlatform,
                                  PaymentProvider provider, String providerMode, boolean simulated) {
        if (journalRepository.findBySourceTypeAndSourceIdAndEventType(
                "CUSTOMER_ORDER_SHARE", shareId, event).isPresent()) {
            return;
        }
        String normalizedCurrency = normalizeCurrency(currency);
        BigDecimal normalizedAmount = requireCurrencyScale(amount, "amount", currencyScale(normalizedCurrency));
        if (normalizedAmount.signum() <= 0) {
            return;
        }
        LedgerAccount holding = platformAccount(LedgerAccountType.PLATFORM_CLEARING, normalizedCurrency);
        LedgerAccount credit = organization == null
                ? platformAccount(LedgerAccountType.PLATFORM_REVENUE, normalizedCurrency)
                : organizationAccount(LedgerAccountType.ORGANIZATION_PAYABLE, normalizedCurrency, organization);
        if (organization == null && !deliveryToPlatform) {
            throw new ApiException(ErrorCode.BAD_REQUEST, "A goods share needs a distributor");
        }
        LedgerJournal journal = new LedgerJournal();
        journal.setSourceType("CUSTOMER_ORDER_SHARE");
        journal.setSourceId(shareId);
        journal.setEventType(event);
        journal.setCurrency(normalizedCurrency);
        journal.setProvider(provider);
        journal.setProviderMode(normalizeProviderMode(providerMode, provider, simulated));
        journal.setDescription(organization == null
                ? "Delivery fee cleared to MyDistro"
                : "Customer order share cleared to " + organization.getName());
        journal.setSimulated(simulated || provider == PaymentProvider.DEMO);
        addEntry(journal, holding, LedgerEntryDirection.DEBIT, normalizedAmount, normalizedCurrency,
                "Held customer funds released");
        addEntry(journal, credit, LedgerEntryDirection.CREDIT, normalizedAmount, normalizedCurrency,
                organization == null ? "MyDistro delivery fee" : "Cleared seller share");
        assertBalanced(journal);
        journalRepository.save(journal);
    }

    private LedgerAccount platformAccount(LedgerAccountType type, String currency) {
        accountRepository.insertPlatformAccountIfMissing(type.name(), currency);
        return accountRepository.findPlatformAccount(type, currency)
                .orElseThrow(() -> new IllegalStateException("Platform ledger account could not be created"));
    }

    private LedgerAccount organizationAccount(LedgerAccountType type, String currency, Organization organization) {
        accountRepository.insertOrganizationAccountIfMissing(type.name(), organization.getId(), currency);
        return accountRepository.findOrganizationAccount(type, currency, organization.getId())
                .orElseThrow(() -> new IllegalStateException("Organization ledger account could not be created"));
    }

    private FinancialBreakdown breakdownFromJournal(LedgerJournal journal) {
        BigDecimal gross = amountFor(journal, LedgerAccountType.PROVIDER_CLEARING, LedgerEntryDirection.DEBIT);
        if (gross == null || gross.signum() <= 0) {
            throw new ApiException(ErrorCode.CONFLICT, "Existing capture journal is incomplete");
        }
        BigDecimal supplier = amountOrZero(journal, LedgerAccountType.ORGANIZATION_PAYABLE,
                LedgerEntryDirection.CREDIT);
        BigDecimal commission = amountOrZero(journal, LedgerAccountType.PLATFORM_REVENUE,
                LedgerEntryDirection.CREDIT);
        BigDecimal legacyProviderFee = amountOrZero(journal, LedgerAccountType.PAYMENT_PROCESSING_PAYABLE,
                LedgerEntryDirection.CREDIT);
        BigDecimal providerFee = journalRepository.findBySourceTypeAndSourceIdAndEventType(
                journal.getSourceType(), journal.getSourceId(), "PROVIDER_FEE_DEDUCTED")
                .map(feeJournal -> amountOrZero(feeJournal, LedgerAccountType.PAYMENT_PROCESSING_EXPENSE,
                        LedgerEntryDirection.DEBIT)).orElse(legacyProviderFee);
        BigDecimal currentSplit = supplier.add(commission);
        BigDecimal legacySellerDeductedProviderFee = currentSplit.add(legacyProviderFee);
        if (gross.compareTo(currentSplit) != 0 && gross.compareTo(legacySellerDeductedProviderFee) != 0) {
            throw new ApiException(ErrorCode.CONFLICT, "Existing capture journal is unbalanced");
        }
        return new FinancialBreakdown(gross, providerFee, commission, supplier,
                journal.getCurrency(), journal.getCommissionRuleId());
    }

    private static BigDecimal amountOrZero(LedgerJournal journal, LedgerAccountType type,
                                           LedgerEntryDirection direction) {
        BigDecimal amount = amountFor(journal, type, direction);
        return amount == null ? BigDecimal.ZERO : amount;
    }

    private static BigDecimal amountFor(LedgerJournal journal, LedgerAccountType type,
                                        LedgerEntryDirection direction) {
        var entries = journal.getEntries().stream()
                .filter(entry -> entry.getAccount().getAccountType() == type && entry.getDirection() == direction)
                .map(LedgerEntry::getAmount).toList();
        return entries.isEmpty() ? null : entries.stream().reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private static int currencyScale(String normalizedCurrency) {
        try {
            int currencyScale = Currency.getInstance(normalizedCurrency).getDefaultFractionDigits();
            if (currencyScale < 0) {
                throw new ApiException(ErrorCode.BAD_REQUEST, "currency must have a defined minor-unit precision");
            }
            return currencyScale;
        } catch (IllegalArgumentException ex) {
            throw new ApiException(ErrorCode.BAD_REQUEST, "currency must be a supported ISO 4217 currency code");
        }
    }

    private static BigDecimal requireCurrencyScale(BigDecimal amount, String field, int currencyScale) {
        try {
            return amount.setScale(currencyScale, RoundingMode.UNNECESSARY);
        } catch (ArithmeticException ex) {
            throw new ApiException(ErrorCode.BAD_REQUEST,
                    field + " exceeds the minor-unit precision for the selected currency");
        }
    }

    private static String normalizeProviderMode(String mode, PaymentProvider provider, boolean simulated) {
        if (simulated || provider == PaymentProvider.DEMO) return "DEMO";
        String normalized = mode == null ? "" : mode.trim().toUpperCase(Locale.ROOT);
        return "TEST".equals(normalized) || "LIVE".equals(normalized) ? normalized : "UNKNOWN";
    }

    private static void addEntry(LedgerJournal journal, LedgerAccount account, LedgerEntryDirection direction,
                                 BigDecimal amount, String currency, String description) {
        if (amount.signum() == 0) return;
        LedgerEntry entry = new LedgerEntry();
        entry.setAccount(account);
        entry.setDirection(direction);
        entry.setAmount(amount);
        entry.setCurrency(currency);
        entry.setDescription(description);
        journal.addEntry(entry);
    }

    private static void assertBalanced(LedgerJournal journal) {
        BigDecimal debit = journal.getEntries().stream()
                .filter(entry -> entry.getDirection() == LedgerEntryDirection.DEBIT)
                .map(LedgerEntry::getAmount).reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal credit = journal.getEntries().stream()
                .filter(entry -> entry.getDirection() == LedgerEntryDirection.CREDIT)
                .map(LedgerEntry::getAmount).reduce(BigDecimal.ZERO, BigDecimal::add);
        if (debit.compareTo(credit) != 0) {
            throw new IllegalStateException("Unbalanced financial journal");
        }
    }

    private static String normalizeCurrency(String currency) {
        String normalized = currency == null ? "" : currency.trim().toUpperCase(Locale.ROOT);
        if (!normalized.matches("[A-Z]{3}")) {
            throw new ApiException(ErrorCode.BAD_REQUEST, "currency must be a three-letter ISO currency code");
        }
        return normalized;
    }

    private static String safeReference(String reference) {
        return reference == null || reference.isBlank() ? "unknown reference" : reference;
    }

    private static void requirePlatformAdmin(AuthenticatedUser actor) {
        if (actor == null || actor.role() != UserRole.SUPER_ADMIN) {
            throw new ApiException(ErrorCode.ACCESS_DENIED);
        }
    }

    public record FinancialBreakdown(BigDecimal gross, BigDecimal providerFee, BigDecimal commission,
                                     BigDecimal supplierAmount, String currency, UUID commissionRuleId) {}
}
