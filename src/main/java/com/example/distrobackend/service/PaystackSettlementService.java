package com.example.distrobackend.service;

import com.example.distrobackend.Domain.entity.*;
import com.example.distrobackend.Domain.enums.*;
import com.example.distrobackend.Exception.ApiException;
import com.example.distrobackend.Exception.ErrorCode;
import com.example.distrobackend.dto.*;
import com.example.distrobackend.repository.*;
import com.example.distrobackend.security.AuthenticatedUser;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.*;

@Service
@RequiredArgsConstructor
public class PaystackSettlementService {
    private final PaystackPaymentService paystackPaymentService;
    private final PayoutBeneficiaryRepository beneficiaryRepository;
    private final SettlementBatchRepository batchRepository;
    private final SupplierSettlementRepository settlementRepository;
    private final OrganizationRepository organizationRepository;
    private final UserRepository userRepository;
    private final PaymentDisputeRepository disputeRepository;
    private final CheckoutPaymentRepository checkoutPaymentRepository;
    private final SupplierPayoutAttemptRepository payoutAttemptRepository;
    private final PaymentRefundRepository paymentRefundRepository;
    private final PaystackSettlementDispatchStore dispatchStore;
    private final PurchaseOrderShipmentRepository purchaseOrderShipmentRepository;
    private final SensitiveDestinationCipher destinationCipher;
    private final DarajaB2cPayoutProvider darajaB2cPayoutProvider;
    private final CustomerOrderShareRepository customerOrderShareRepository;

    @Value("${logiflow.settlements.delivery-hold-days:7}")
    private int deliveryHoldDays = 7;

    @Value("${paystack.beneficiary-review-required:false}")
    private boolean beneficiaryReviewRequired;

    @Value("${paystack.test-auto-settlement-enabled:false}")
    private boolean testAutoSettlementEnabled;

    @PostConstruct
    void validateDeliveryHoldConfiguration() {
        if (deliveryHoldDays < 0 || deliveryHoldDays > 365) {
            throw new IllegalStateException(
                    "logiflow.settlements.delivery-hold-days must be between 0 and 365");
        }
        if (testAutoSettlementEnabled && (!paystackPaymentService.enabled()
                || !paystackPaymentService.transfersEnabled()
                || !"TEST".equals(paystackPaymentService.mode()))) {
            throw new IllegalStateException("PAYSTACK_TEST_AUTO_SETTLEMENT_ENABLED=true requires "
                    + "PAYSTACK_ENABLED=true, PAYSTACK_TRANSFERS_ENABLED=true and PAYSTACK_MODE=test");
        }
    }

    @Transactional
    public PayoutBeneficiaryResponse createBeneficiary(AuthenticatedUser actor,
                                                       CreatePayoutBeneficiaryRequest request) {
        requireOrganizationAdmin(actor);
        if (request == null || !request.detailsConfirmed()) {
            throw new ApiException(ErrorCode.BAD_REQUEST,
                    "Confirm the payout destination details before submitting");
        }
        PayoutMethod method = parseMethod(request.method());
        PaymentProvider provider = parseBeneficiaryProvider(request.provider());
        String currency = normalizeCurrency(request.currency());
        String accountName = requireText(request.accountName(), "accountName");
        String accountNumber;
        String bankCode = clean(request.bankCode());
        String providerMode;
        String encryptedDestination = null;
        PaystackPaymentService.Recipient recipient = null;
        if (provider == PaymentProvider.DARAJA) {
            if (method != PayoutMethod.MOBILE_MONEY) {
                throw new ApiException(ErrorCode.BAD_REQUEST,
                        "Daraja B2C supports M-Pesa mobile destinations only; bank accounts require Paystack");
            }
            if (!darajaB2cPayoutProvider.enabled()) {
                throw new ApiException(ErrorCode.PAYMENT_NOT_CONFIGURED, "Daraja B2C payouts are disabled");
            }
            accountNumber = normalizeMobile(request.mobileNumber());
            providerMode = darajaB2cPayoutProvider.mode();
            bankCode = null;
            encryptedDestination = destinationCipher.encrypt(accountNumber);
        } else if (method == PayoutMethod.BANK_ACCOUNT) {
            accountNumber = requireDigits(request.accountNumber(), "accountNumber");
            PaystackPaymentService.DestinationOption bank = findDestinationOption(
                    paystackPaymentService.listBankDestinations(currency), bankCode);
            PaystackPaymentService.ResolvedBankAccount resolved = paystackPaymentService.resolveBankAccount(
                    accountNumber, bank.code(), currency);
            if (!sameAccountName(accountName, resolved.accountName())) {
                throw new ApiException(ErrorCode.CONFLICT,
                        "Confirmed account name does not match the name returned by Paystack; resolve the account again");
            }
            accountName = resolved.accountName();
            bankCode = bank.code();
            providerMode = paystackPaymentService.mode();
        } else {
            accountNumber = normalizeMobile(request.mobileNumber());
            PaystackPaymentService.DestinationOption mobileProvider = findDestinationOption(
                    paystackPaymentService.listMobileMoneyDestinations(currency), bankCode);
            bankCode = mobileProvider.code();
            providerMode = paystackPaymentService.mode();
        }
        Organization organization = organizationRepository.findByIdForUpdate(actor.organizationId())
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Organization not found"));
        if (!beneficiaryReviewRequired && beneficiaryRepository
                .findByOrganization_IdAndStatusAndCurrencyAndProviderAndProviderMode(organization.getId(),
                        PayoutBeneficiaryStatus.ACTIVE, currency, provider, providerMode).isPresent()) {
            throw new ApiException(ErrorCode.CONFLICT,
                    "The organization already has an active payout beneficiary for this currency");
        }
        if (provider == PaymentProvider.PAYSTACK) {
            try {
                recipient = paystackPaymentService.createRecipient(
                        method, accountName, accountNumber, bankCode, currency, clean(request.email()));
            } catch (PaystackPaymentService.ProviderOutcomeUnknownException ex) {
                throw new ApiException(ErrorCode.PAYMENT_NOT_CONFIGURED,
                        "Paystack recipient creation could not be confirmed; check Paystack before submitting again");
            }
        }

        PayoutBeneficiary beneficiary = new PayoutBeneficiary();
        beneficiary.setOrganization(organization);
        beneficiary.setMethod(method);
        beneficiary.setProvider(provider);
        beneficiary.setProviderMode(providerMode);
        beneficiary.setCurrency(currency);
        beneficiary.setAccountName(accountName);
        beneficiary.setAccountMask(mask(accountNumber));
        beneficiary.setBankCode(bankCode);
        beneficiary.setProviderRecipientCode(recipient == null ? null : recipient.recipientCode());
        beneficiary.setEncryptedDestination(encryptedDestination);
        beneficiary.setStatus(beneficiaryReviewRequired
                ? PayoutBeneficiaryStatus.PENDING_REVIEW : PayoutBeneficiaryStatus.ACTIVE);
        beneficiary.setCreatedBy(userRepository.getReferenceById(actor.userId()));
        beneficiary.setReviewNote(beneficiaryReviewRequired
                ? "Submitted for platform review"
                : "Provider destination created; organization administrator confirmed the details");
        return PayoutBeneficiaryResponse.from(beneficiaryRepository.save(beneficiary));
    }

    /**
     * Replaces an organization's payout destination while retaining the old record
     * for audit/history. Existing in-flight settlements must finish before a
     * destination can be replaced, so an approved payout cannot silently change.
     */
    @Transactional
    public PayoutBeneficiaryResponse replaceOwnBeneficiary(AuthenticatedUser actor, UUID beneficiaryId,
                                                           CreatePayoutBeneficiaryRequest request) {
        requireOrganizationAdmin(actor);
        PayoutBeneficiary current = beneficiaryRepository
                .findByIdAndOrganizationForUpdate(beneficiaryId, actor.organizationId())
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Payout beneficiary not found"));
        if (settlementRepository.existsByBeneficiary_IdAndStatusIn(beneficiaryId,
                List.of(SupplierSettlementStatus.PENDING, SupplierSettlementStatus.PROCESSING))) {
            throw new ApiException(ErrorCode.CONFLICT,
                    "This destination is attached to an unsettled payout; resolve it before changing details");
        }
        current.setStatus(PayoutBeneficiaryStatus.SUSPENDED);
        current.setReviewNote("Replaced by an organization administrator");
        beneficiaryRepository.saveAndFlush(current);
        return createBeneficiary(actor, request);
    }

    @Transactional
    public void suspendOwnBeneficiary(AuthenticatedUser actor, UUID beneficiaryId) {
        requireOrganizationAdmin(actor);
        PayoutBeneficiary beneficiary = beneficiaryRepository
                .findByIdAndOrganizationForUpdate(beneficiaryId, actor.organizationId())
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Payout beneficiary not found"));
        if (settlementRepository.existsByBeneficiary_IdAndStatusIn(beneficiaryId,
                List.of(SupplierSettlementStatus.PENDING, SupplierSettlementStatus.PROCESSING))) {
            throw new ApiException(ErrorCode.CONFLICT,
                    "This destination is attached to an unsettled payout; resolve it before removing it");
        }
        if (beneficiary.getStatus() == PayoutBeneficiaryStatus.SUSPENDED) return;
        beneficiary.setStatus(PayoutBeneficiaryStatus.SUSPENDED);
        beneficiary.setReviewNote("Suspended by an organization administrator");
        beneficiaryRepository.save(beneficiary);
    }

    @Transactional(readOnly = true)
    public List<PayoutDestinationOptionResponse> listBankDestinations(AuthenticatedUser actor, String currency) {
        requireOrganizationAdmin(actor);
        String normalizedCurrency = normalizeCurrency(currency);
        return paystackPaymentService.listBankDestinations(normalizedCurrency).stream()
                .map(option -> new PayoutDestinationOptionResponse(option.name(), option.code(),
                        option.currency(), option.type(), option.active()))
                .toList();
    }

    @Transactional(readOnly = true)
    public List<PayoutDestinationOptionResponse> listMobileMoneyDestinations(
            AuthenticatedUser actor, String currency) {
        return listMobileMoneyDestinations(actor, currency, PaymentProvider.PAYSTACK);
    }

    @Transactional(readOnly = true)
    public List<PayoutDestinationOptionResponse> listMobileMoneyDestinations(
            AuthenticatedUser actor, String currency, PaymentProvider provider) {
        requireOrganizationAdmin(actor);
        String normalizedCurrency = normalizeCurrency(currency);
        if (provider == PaymentProvider.DARAJA) {
            if (!darajaB2cPayoutProvider.enabled()) {
                throw new ApiException(ErrorCode.PAYMENT_NOT_CONFIGURED, "Daraja B2C payouts are disabled");
            }
            return List.of(new PayoutDestinationOptionResponse("Safaricom M-Pesa", "MPESA", normalizedCurrency,
                    "mobile_money", true));
        }
        if (provider != PaymentProvider.PAYSTACK) {
            throw new ApiException(ErrorCode.BAD_REQUEST, "provider must be PAYSTACK or DARAJA");
        }
        return paystackPaymentService.listMobileMoneyDestinations(normalizedCurrency).stream()
                .map(option -> new PayoutDestinationOptionResponse(option.name(), option.code(),
                        option.currency(), option.type(), option.active()))
                .toList();
    }

    @Transactional(readOnly = true)
    public ResolvedPayoutBankAccountResponse resolveBankAccount(
            AuthenticatedUser actor, ResolvePayoutBankAccountRequest request) {
        requireOrganizationAdmin(actor);
        String currency = normalizeCurrency(request.currency());
        String accountNumber = requireDigits(request.accountNumber(), "accountNumber");
        PaystackPaymentService.DestinationOption bank = findDestinationOption(
                paystackPaymentService.listBankDestinations(currency), request.bankCode());
        PaystackPaymentService.ResolvedBankAccount resolved = paystackPaymentService.resolveBankAccount(
                accountNumber, bank.code(), currency);
        return new ResolvedPayoutBankAccountResponse(resolved.accountName(), bank.code(), bank.name(),
                currency, mask(accountNumber));
    }

    @Transactional(readOnly = true)
    public Page<PayoutBeneficiaryResponse> listOwnBeneficiaries(AuthenticatedUser actor, Pageable pageable) {
        requireOrganization(actor);
        return beneficiaryRepository.findByOrganization_IdOrderByCreatedAtDesc(actor.organizationId(), pageable)
                .map(PayoutBeneficiaryResponse::from);
    }

    @Transactional(readOnly = true)
    public Page<PayoutBeneficiaryResponse> listBeneficiaries(AuthenticatedUser actor, Pageable pageable) {
        requirePlatformAdmin(actor);
        return beneficiaryRepository.findAll(pageable).map(PayoutBeneficiaryResponse::from);
    }

    @Transactional
    public PayoutBeneficiaryResponse reviewBeneficiary(AuthenticatedUser actor, UUID beneficiaryId,
                                                       ReviewPayoutBeneficiaryRequest request) {
        requirePlatformAdmin(actor);
        PayoutBeneficiary beneficiary = beneficiaryRepository.findByIdForUpdate(beneficiaryId)
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Payout beneficiary not found"));
        String note = clean(request.note());
        if (Boolean.TRUE.equals(request.approve())) {
            organizationRepository.findByIdForUpdate(beneficiary.getOrganization().getId())
                    .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Organization not found"));
            beneficiaryRepository.findByOrganization_IdAndStatusAndCurrencyAndProviderAndProviderMode(
                            beneficiary.getOrganization().getId(), PayoutBeneficiaryStatus.ACTIVE,
                            beneficiary.getCurrency(), beneficiary.getProvider(), beneficiary.getProviderMode())
                    .filter(existing -> !existing.getId().equals(beneficiaryId))
                    .ifPresent(existing -> {
                        throw new ApiException(ErrorCode.CONFLICT,
                                "The organization already has an active beneficiary for this currency");
                    });
            beneficiary.setStatus(PayoutBeneficiaryStatus.ACTIVE);
        } else {
            beneficiary.setStatus(PayoutBeneficiaryStatus.REJECTED);
        }
        beneficiary.setReviewedBy(userRepository.getReferenceById(actor.userId()));
        beneficiary.setReviewedAt(OffsetDateTime.now());
        beneficiary.setReviewNote(note == null
                ? (Boolean.TRUE.equals(request.approve()) ? "Beneficiary approved" : "Beneficiary rejected") : note);
        return PayoutBeneficiaryResponse.from(beneficiaryRepository.save(beneficiary));
    }

    @Transactional(readOnly = true)
    public Page<SupplierSettlementAdminResponse> listSettlements(AuthenticatedUser actor,
                                                                 SupplierSettlementStatus status,
                                                                 PaymentProvider provider,
                                                                 Pageable pageable) {
        requirePlatformAdmin(actor);
        SupplierSettlementStatus requested = status == null ? SupplierSettlementStatus.PENDING : status;
        Page<SupplierSettlement> settlements = provider == null
                ? settlementRepository.findByStatusOrderByCreatedAtDescIdDesc(requested, pageable)
                : settlementRepository.findByStatusAndProviderOrderByCreatedAtDescIdDesc(
                        requested, provider, pageable);
        return settlements
                .map(SupplierSettlementAdminResponse::from);
    }

    @Transactional(readOnly = true)
    public Page<SupplierPayoutAttemptResponse> listPayoutAttempts(AuthenticatedUser actor,
                                                                  UUID settlementId,
                                                                  Pageable pageable) {
        requirePlatformAdmin(actor);
        if (!settlementRepository.existsById(settlementId)) {
            throw new ApiException(ErrorCode.NOT_FOUND, "Supplier settlement not found");
        }
        int page = Math.max(0, pageable.getPageNumber());
        int size = Math.max(1, Math.min(pageable.getPageSize(), 100));
        return payoutAttemptRepository.findBySettlement_IdOrderByAttemptNumberDesc(
                        settlementId, org.springframework.data.domain.PageRequest.of(page, size))
                .map(SupplierPayoutAttemptResponse::from);
    }

    @Transactional
    public SettlementBatchResponse createBatch(AuthenticatedUser actor, CreateSettlementBatchRequest request) {
        requirePlatformAdmin(actor);
        List<UUID> ids = request.settlementIds().stream().distinct().toList();
        if (ids.size() != request.settlementIds().size()) {
            throw new ApiException(ErrorCode.BAD_REQUEST, "Settlement IDs must be unique");
        }
        List<SupplierSettlement> observedSettlements = settlementRepository.findAllById(ids);
        if (observedSettlements.size() != ids.size()) {
            throw new ApiException(ErrorCode.NOT_FOUND, "Supplier settlement not found");
        }
        observedSettlements.stream().filter(s -> s.getAllocation() != null)
                .map(s -> s.getAllocation().getPayment().getId()).distinct().sorted()
                .forEach(paymentId -> checkoutPaymentRepository.findByIdForUpdate(paymentId)
                        .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Checkout payment not found")));
        observedSettlements.stream().filter(s -> s.getCustomerOrderShare() != null)
                .map(s -> s.getCustomerOrderShare().getId()).distinct().sorted()
                .forEach(shareId -> customerOrderShareRepository.findByIdForUpdate(shareId)
                        .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Customer-order share not found")));
        List<SupplierSettlement> settlements = ids.stream()
                .map(id -> settlementRepository.findByIdForUpdate(id)
                        .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Supplier settlement not found")))
                .toList();
        String currency = null;
        PaymentProvider payoutProvider = null;
        String payoutMode = null;
        BigDecimal total = BigDecimal.ZERO;
        for (SupplierSettlement settlement : settlements) {
            validateBatchCandidate(settlement);
            PaymentProvider collectionProvider = settlement.getCollectionProvider();
            if (collectionProvider != PaymentProvider.PAYSTACK && collectionProvider != PaymentProvider.DARAJA) {
                throw new ApiException(ErrorCode.PAYMENT_STATE_CONFLICT,
                        "Only real Paystack or Daraja collections can fund organization payouts");
            }
            String expectedMode = providerMode(collectionProvider);
            if (!Objects.equals(settlement.getCollectionProviderMode(), expectedMode)) {
                throw new ApiException(ErrorCode.PAYMENT_STATE_CONFLICT,
                        "Payouts must use the same provider environment as the verified collection");
            }
            if (payoutProvider == null) {
                payoutProvider = collectionProvider;
                payoutMode = expectedMode;
            } else if (payoutProvider != collectionProvider || !Objects.equals(payoutMode, expectedMode)) {
                throw new ApiException(ErrorCode.BAD_REQUEST,
                        "A settlement batch cannot mix payout providers or TEST/LIVE modes");
            }
            if (currency == null) currency = normalizeCurrency(settlement.getCurrency());
            if (!currency.equalsIgnoreCase(settlement.getCurrency())) {
                throw new ApiException(ErrorCode.BAD_REQUEST, "A settlement batch cannot mix currencies");
            }
            PayoutBeneficiary beneficiary = beneficiaryRepository
                    .findByOrganization_IdAndStatusAndCurrencyAndProviderAndProviderMode(
                            settlement.getSupplierOrganization().getId(), PayoutBeneficiaryStatus.ACTIVE,
                            currency, collectionProvider, expectedMode)
                    .orElseThrow(() -> new ApiException(ErrorCode.CONFLICT,
                            "Supplier organization has no active payout destination for the collection provider and mode"));
            settlement.setBeneficiary(beneficiary);
            settlement.setProvider(collectionProvider);
            settlement.setProviderMode(expectedMode);
            settlement.setPayoutReference("lf_settlement_" + UUID.randomUUID().toString().replace("-", ""));
            total = total.add(settlement.getAmount());
        }
        SettlementBatch batch = new SettlementBatch();
        batch.setProvider(payoutProvider);
        batch.setProviderMode(payoutMode);
        batch.setExecutionMode("MANUAL");
        batch.setStatus(SettlementBatchStatus.PENDING_APPROVAL);
        batch.setCurrency(currency);
        batch.setTotalAmount(total);
        batch.setSettlementCount(settlements.size());
        batch.setCreatedBy(userRepository.getReferenceById(actor.userId()));
        batch.setNote(clean(request.note()));
        batch = batchRepository.saveAndFlush(batch);
        for (SupplierSettlement settlement : settlements) {
            settlement.setSettlementBatch(batch);
            settlementRepository.save(settlement);
        }
        return SettlementBatchResponse.from(batch);
    }

    @Transactional(readOnly = true)
    public Page<SettlementBatchResponse> listBatches(AuthenticatedUser actor, Pageable pageable) {
        requirePlatformAdmin(actor);
        return batchRepository.findAllByOrderByCreatedAtDesc(pageable).map(SettlementBatchResponse::from);
    }

    @Transactional
    public SettlementBatchResponse approveBatch(AuthenticatedUser actor, UUID batchId) {
        requirePlatformAdmin(actor);
        SettlementBatch batch = lockBatch(batchId);
        if (batch.getStatus() != SettlementBatchStatus.PENDING_APPROVAL) {
            throw new ApiException(ErrorCode.PAYMENT_STATE_CONFLICT, "Only a pending settlement batch can be approved");
        }
        batch.setStatus(SettlementBatchStatus.APPROVED);
        batch.setApprovedBy(userRepository.getReferenceById(actor.userId()));
        batch.setApprovedAt(OffsetDateTime.now());
        return SettlementBatchResponse.from(batchRepository.save(batch));
    }

    public SettlementBatchResponse executeBatch(AuthenticatedUser actor, UUID batchId) {
        requirePlatformAdmin(actor);
        SettlementBatchResponse observedBatch = dispatchStore.getBatch(batchId);
        PaymentProvider provider = parseProvider(observedBatch.provider());
        requireTransfersEnabled(provider);
        List<UUID> settlementIds = dispatchStore.beginBatch(batchId, providerMode(provider));
        settlementIds.forEach(id -> dispatchAttempt(id, false));
        return dispatchStore.finishBatch(batchId);
    }

    /** Creates an auditable, one-settlement batch for the guarded TEST-only automation. */
    @Transactional
    public UUID createAutomaticTestBatchIfEligible(UUID settlementId) {
        requireTestAutomation();
        SupplierSettlement observed = settlementRepository.findById(settlementId).orElse(null);
        if (observed == null || observed.getSettlementBatch() != null) return null;
        if (observed.getCollectionProvider() != PaymentProvider.PAYSTACK
                || !"TEST".equals(observed.getCollectionProviderMode())) return null;
        lockSettlementSource(observed);
        SupplierSettlement settlement = settlementRepository.findByIdForUpdate(settlementId).orElse(null);
        if (settlement == null || settlement.getSettlementBatch() != null) return null;
        validateBatchCandidate(settlement);
        PayoutBeneficiary beneficiary = beneficiaryRepository
                .findByOrganization_IdAndStatusAndCurrencyAndProviderAndProviderMode(
                        settlement.getSupplierOrganization().getId(), PayoutBeneficiaryStatus.ACTIVE,
                        normalizeCurrency(settlement.getCurrency()), PaymentProvider.PAYSTACK, "TEST")
                .orElse(null);
        if (beneficiary == null) return null;
        requireBeneficiaryMode(beneficiary, "TEST");

        SettlementBatch batch = new SettlementBatch();
        batch.setProvider(PaymentProvider.PAYSTACK);
        batch.setProviderMode("TEST");
        batch.setExecutionMode("TEST_AUTOMATIC");
        // The automated approval is explicit in executionMode; it is not attributed to a human.
        batch.setStatus(SettlementBatchStatus.APPROVED);
        batch.setApprovedAt(OffsetDateTime.now());
        batch.setCurrency(normalizeCurrency(settlement.getCurrency()));
        batch.setTotalAmount(settlement.getAmount());
        batch.setSettlementCount(1);
        batch.setNote("Automatically dispatched after delivery eligibility in Paystack TEST mode");
        batch = batchRepository.saveAndFlush(batch);

        settlement.setBeneficiary(beneficiary);
        settlement.setProvider(PaymentProvider.PAYSTACK);
        settlement.setProviderMode("TEST");
        settlement.setSettlementBatch(batch);
        settlementRepository.saveAndFlush(settlement);
        return batch.getId();
    }

    /** Resumes a committed automatic batch after a restart, but never under LIVE credentials. */
    public SettlementBatchResponse executeAutomaticTestBatch(UUID batchId) {
        requireTestAutomation();
        requireTransfersEnabled();
        List<UUID> settlementIds = dispatchStore.beginBatch(batchId, "TEST");
        settlementIds.forEach(id -> dispatchAttempt(id, false));
        return dispatchStore.finishBatch(batchId);
    }

    public SupplierSettlementAdminResponse retrySettlement(AuthenticatedUser actor, UUID settlementId) {
        requirePlatformAdmin(actor);
        SupplierSettlementAdminResponse observed = dispatchStore.getSettlement(settlementId);
        requireTransfersEnabled(parseProvider(observed.provider()));
        dispatchAttempt(settlementId, true);
        return dispatchStore.getSettlement(settlementId);
    }

    @Transactional
    public SupplierSettlementAdminResponse reassignBeneficiary(
            AuthenticatedUser actor, UUID settlementId, ReassignSettlementBeneficiaryRequest request) {
        requirePlatformAdmin(actor);
        if (request == null || request.beneficiaryId() == null) {
            throw new ApiException(ErrorCode.BAD_REQUEST, "A replacement beneficiary is required");
        }
        SupplierSettlement observed = settlementRepository.findById(settlementId)
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Supplier settlement not found"));
        lockSettlementSource(observed);
        SupplierSettlement settlement = settlementRepository.findByIdForUpdate(settlementId)
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Supplier settlement not found"));
        if (settlement.getStatus() != SupplierSettlementStatus.FAILED
                && settlement.getStatus() != SupplierSettlementStatus.REVERSED) {
            throw new ApiException(ErrorCode.PAYMENT_STATE_CONFLICT,
                    "Only failed or reversed settlements can be assigned a replacement beneficiary");
        }
        PayoutBeneficiary beneficiary = beneficiaryRepository.findByIdForUpdate(request.beneficiaryId())
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Payout beneficiary not found"));
        if (beneficiary.getStatus() != PayoutBeneficiaryStatus.ACTIVE
                || !beneficiary.getOrganization().getId().equals(settlement.getSupplierOrganization().getId())
                || !beneficiary.getCurrency().equalsIgnoreCase(settlement.getCurrency())
                || beneficiary.getProvider() != settlement.getProvider()
                || !Objects.equals(beneficiary.getProviderMode(), settlement.getProviderMode())) {
            throw new ApiException(ErrorCode.CONFLICT,
                    "Replacement beneficiary must be active and match the supplier and settlement currency");
        }
        settlement.setBeneficiary(beneficiary);
        return SupplierSettlementAdminResponse.from(settlementRepository.save(settlement));
    }

    /** Internal recovery for a batch execution interrupted before this pending item was dispatched. */
    public void resumePendingSettlement(UUID settlementId) {
        dispatchAttempt(settlementId, false);
    }

    private void dispatchAttempt(UUID settlementId, boolean retry) {
        SupplierSettlement observed = settlementRepository.findById(settlementId)
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Supplier settlement not found"));
        PaymentProvider provider = observed.getProvider();
        String mode = observed.getProviderMode();
        if (provider == null || !Objects.equals(mode, providerMode(provider))) {
            throw new ApiException(ErrorCode.PAYMENT_STATE_CONFLICT,
                    "Settlement provider mode no longer matches the configured payout credentials");
        }
        PaystackSettlementDispatchStore.Attempt attempt = dispatchStore.prepareAttempt(
                settlementId, retry, mode);
        if (attempt == null) return;
        if (provider == PaymentProvider.PAYSTACK) {
            try {
                PaystackPaymentService.Transfer transfer = paystackPaymentService.initiateTransfer(
                        attempt.reference(), attempt.amount(), attempt.currency(), attempt.recipientCode(),
                        "LogiFlow supplier settlement " + attempt.settlementId());
                dispatchStore.complete(attempt, transfer, null, false);
            } catch (PaystackPaymentService.ProviderOutcomeUnknownException ex) {
                dispatchStore.complete(attempt, null, null, true);
            } catch (ApiException ex) {
                dispatchStore.complete(attempt, null, ex.getMessage(), false);
            }
        } else if (provider == PaymentProvider.DARAJA) {
            try {
                String phone = destinationCipher.decrypt(attempt.encryptedDestination());
                DarajaB2cPayoutProvider.Ack ack = darajaB2cPayoutProvider.pay(
                        attempt.reference(), attempt.amount(), attempt.currency(), phone,
                        "LogiFlow supplier settlement " + attempt.settlementId());
                dispatchStore.markDarajaAccepted(attempt, ack.conversationId());
            } catch (DarajaB2cPayoutProvider.DarajaOutcomeUnknownException ex) {
                dispatchStore.markOutcomeUnknown(attempt);
            } catch (ApiException ex) {
                dispatchStore.complete(attempt, null, ex.getMessage(), false);
            }
        } else {
            dispatchStore.complete(attempt, null, "Unsupported payout provider", false);
        }
    }

    public void processDarajaB2cCallback(tools.jackson.databind.JsonNode payload, boolean timeout) {
        dispatchStore.processDarajaB2cCallback(payload, timeout);
    }

    public void markStaleDarajaAttemptUnknown(UUID attemptId) {
        dispatchStore.markStaleDarajaAttemptUnknown(attemptId);
    }

    public void manuallyResolveDarajaAttempt(AuthenticatedUser actor, UUID settlementId, UUID attemptId,
                                             ResolveDarajaPayoutAttemptRequest request) {
        requirePlatformAdmin(actor);
        dispatchStore.manuallyResolveDarajaAttempt(actor, settlementId, attemptId, request);
    }

    public void processPaystackWebhook(PaystackPaymentService.Webhook webhook) {
        dispatchStore.processPaystackWebhook(webhook);
    }

    @Transactional
    public Optional<PaystackSettlementDispatchStore.AttemptVerification> claimAttemptVerification(
            UUID attemptId, OffsetDateTime startedBefore, OffsetDateTime checkedBefore, OffsetDateTime checkedAt) {
        return dispatchStore.claimAttemptVerification(attemptId, startedBefore, checkedBefore, checkedAt);
    }

    @Transactional
    public void markPaystackTransferNotFound(String reference) {
        dispatchStore.markPaystackTransferNotFound(reference);
    }

    private void validateBatchCandidate(SupplierSettlement settlement) {
        if (settlement.isDemo() || settlement.getStatus() != SupplierSettlementStatus.PENDING
                || settlement.getSettlementBatch() != null || settlement.getAmount() == null
                || settlement.getAmount().signum() <= 0) {
            throw new ApiException(ErrorCode.PAYMENT_STATE_CONFLICT,
                    "Only non-demo, unbatched pending settlements can be selected");
        }
        lockSettlementSource(settlement);
        PaymentProvider collectionProvider = settlement.getCollectionProvider();
        if ((collectionProvider == PaymentProvider.PAYSTACK || collectionProvider == PaymentProvider.DARAJA)
                && !Objects.equals(settlement.getCollectionProviderMode(), providerMode(collectionProvider))) {
            throw new ApiException(ErrorCode.PAYMENT_STATE_CONFLICT,
                    "A provider-funded settlement can only be paid in the same provider mode as its collection; "
                            + "payments with an unknown historical mode cannot be paid automatically");
        }
        if (settlement.getAllocation() != null) {
            CheckoutPayment payment = settlement.getAllocation().getPayment();
            requireDeliveryHoldElapsed(settlement);
            boolean hasUnclearedDispute = disputeRepository.existsUnclearedForPaymentOrReference(
                    payment.getId(), payment.getProviderReference());
            boolean hasOpenRefund = paymentRefundRepository.existsByPayment_IdAndStatusIn(payment.getId(),
                    Set.of(RefundStatus.REQUESTED, RefundStatus.PENDING, RefundStatus.PROCESSING));
            if (hasUnclearedDispute || hasOpenRefund) {
                throw new ApiException(ErrorCode.PAYMENT_STATE_CONFLICT,
                        "This settlement is blocked by an open refund or unresolved/unreviewed payment dispute");
            }
        } else {
            CustomerOrderShare share = settlement.getCustomerOrderShare();
            if (share == null || share.getStatus() != CustomerShareStatus.CLEARED
                    || share.getOrganization() == null
                    || !Objects.equals(share.getOrganization().getId(), settlement.getSupplierOrganization().getId())) {
                throw new ApiException(ErrorCode.PAYMENT_STATE_CONFLICT,
                        "Customer-order settlement requires a cleared share belonging to this organization");
            }
        }
    }

    private void lockSettlementSource(SupplierSettlement settlement) {
        if (settlement.getAllocation() != null) {
            checkoutPaymentRepository.findByIdForUpdate(settlement.getAllocation().getPayment().getId())
                    .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Checkout payment not found"));
        } else if (settlement.getCustomerOrderShare() != null) {
            CustomerOrderShare share = customerOrderShareRepository.findByIdForUpdate(
                            settlement.getCustomerOrderShare().getId())
                    .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Customer-order share not found"));
            if (share.getStatus() != CustomerShareStatus.CLEARED) {
                throw new ApiException(ErrorCode.PAYMENT_STATE_CONFLICT,
                        "Customer-order share is not released for payout");
            }
        } else {
            throw new ApiException(ErrorCode.PAYMENT_STATE_CONFLICT, "Settlement has no supported source record");
        }
    }

    private static void requireBeneficiaryMode(PayoutBeneficiary beneficiary, String expectedMode) {
        if (expectedMode == null || !expectedMode.equals(beneficiary.getProviderMode())) {
            throw new ApiException(ErrorCode.PAYMENT_STATE_CONFLICT,
                    "The active payout beneficiary was not created in the current Paystack mode; "
                            + "register and approve a beneficiary for this environment before payout");
        }
    }

    private void requireTestAutomation() {
        if (!testAutoSettlementEnabled || !paystackPaymentService.enabled()
                || !paystackPaymentService.transfersEnabled()
                || !"TEST".equals(paystackPaymentService.mode())) {
            throw new ApiException(ErrorCode.PAYMENT_NOT_CONFIGURED,
                    "Automatic settlement requires its explicit flag, enabled Paystack transfers, and TEST mode");
        }
    }

    private void requireDeliveryHoldElapsed(SupplierSettlement settlement) {
        UUID purchaseOrderId = settlement.getAllocation().getPurchaseOrder().getId();
        PurchaseOrderShipment shipment = purchaseOrderShipmentRepository
                .findByPurchaseOrderIdForUpdate(purchaseOrderId)
                .orElseThrow(() -> new ApiException(ErrorCode.PAYMENT_STATE_CONFLICT,
                        "Supplier settlement is unavailable until its purchase order shipment is received"));
        if (shipment.getStatus() != PurchaseOrderShipmentStatus.RECEIVED || shipment.getReceivedAt() == null) {
            throw new ApiException(ErrorCode.PAYMENT_STATE_CONFLICT,
                    "Supplier settlement is unavailable until the distributor confirms shipment receipt");
        }
        OffsetDateTime releaseAt = shipment.getReceivedAt().plusDays(deliveryHoldDays);
        if (OffsetDateTime.now().isBefore(releaseAt)) {
            throw new ApiException(ErrorCode.PAYMENT_STATE_CONFLICT,
                    "Supplier settlement is held until the post-receipt return period ends at " + releaseAt);
        }
    }

    private SettlementBatch lockBatch(UUID batchId) {
        return batchRepository.findByIdForUpdate(batchId)
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Settlement batch not found"));
    }

    private void requireTransfersEnabled() {
        requireTransfersEnabled(PaymentProvider.PAYSTACK);
    }

    private void requireTransfersEnabled(PaymentProvider provider) {
        if (provider == PaymentProvider.DARAJA && darajaB2cPayoutProvider.enabled()) return;
        if (provider == PaymentProvider.PAYSTACK && paystackPaymentService.transfersEnabled()) return;
        if (provider == PaymentProvider.DARAJA) {
            throw new ApiException(ErrorCode.PAYMENT_NOT_CONFIGURED, "Daraja B2C payouts are disabled");
        }
        if (provider == PaymentProvider.PAYSTACK) {
            throw new ApiException(ErrorCode.PAYMENT_NOT_CONFIGURED, "Paystack transfers are disabled");
        }
        throw new ApiException(ErrorCode.PAYMENT_NOT_CONFIGURED, "Unsupported settlement payout provider");
    }

    private static PaymentProvider parseProvider(String provider) {
        try {
            return PaymentProvider.valueOf(provider);
        } catch (RuntimeException ex) {
            throw new ApiException(ErrorCode.PAYMENT_STATE_CONFLICT,
                    "Settlement has no supported payout provider");
        }
    }

    private String providerMode(PaymentProvider provider) {
        return switch (provider) {
            case PAYSTACK -> paystackPaymentService.mode();
            case DARAJA -> darajaB2cPayoutProvider.mode();
            case DEMO -> "DEMO";
        };
    }

    private static PaymentProvider parseBeneficiaryProvider(String value) {
        if (value == null || value.isBlank()) return PaymentProvider.PAYSTACK;
        try {
            PaymentProvider provider = PaymentProvider.valueOf(value.trim().toUpperCase(Locale.ROOT));
            if (provider == PaymentProvider.PAYSTACK || provider == PaymentProvider.DARAJA) return provider;
        } catch (RuntimeException ignored) {
            // Return the same validation error for unknown and unsupported providers.
        }
        throw new ApiException(ErrorCode.BAD_REQUEST, "provider must be PAYSTACK or DARAJA");
    }

    private static PayoutMethod parseMethod(String value) {
        try {
            return PayoutMethod.valueOf(value.trim().toUpperCase(Locale.ROOT));
        } catch (RuntimeException ex) {
            throw new ApiException(ErrorCode.BAD_REQUEST, "method must be MOBILE_MONEY or BANK_ACCOUNT");
        }
    }

    private static PaystackPaymentService.DestinationOption findDestinationOption(
            List<PaystackPaymentService.DestinationOption> options, String code) {
        String requestedCode = clean(code);
        return options.stream()
                .filter(option -> option.code().equalsIgnoreCase(requestedCode == null ? "" : requestedCode))
                .findFirst()
                .orElseThrow(() -> new ApiException(ErrorCode.BAD_REQUEST,
                        "Select an active payout destination returned by Paystack"));
    }

    private static boolean sameAccountName(String submitted, String resolved) {
        return normalizeAccountName(submitted).equals(normalizeAccountName(resolved));
    }

    private static String normalizeAccountName(String value) {
        return value == null ? "" : value.trim().replaceAll("\\s+", " ").toUpperCase(Locale.ROOT);
    }

    private static String normalizeMobile(String value) {
        String number = requireDigits(value, "mobileNumber");
        if (!number.matches("254[17][0-9]{8}")) {
            throw new ApiException(ErrorCode.BAD_REQUEST, "mobileNumber must use 254XXXXXXXXX format");
        }
        return number;
    }

    private static String requireDigits(String value, String field) {
        String clean = value == null ? "" : value.replaceAll("[^0-9]", "");
        if (clean.isBlank() || clean.length() > 40) throw new ApiException(ErrorCode.BAD_REQUEST, field + " is invalid");
        return clean;
    }

    private static String normalizeCurrency(String value) {
        if (value == null || !"KES".equalsIgnoreCase(value.trim())) {
            throw new ApiException(ErrorCode.BAD_REQUEST, "Only KES settlement accounts are supported");
        }
        return "KES";
    }

    private static String requireText(String value, String field) {
        String clean = clean(value);
        if (clean == null) throw new ApiException(ErrorCode.BAD_REQUEST, field + " is required");
        return clean;
    }

    private static String mask(String value) {
        return "****" + value.substring(Math.max(0, value.length() - 4));
    }

    private static String clean(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static void requireOrganization(AuthenticatedUser actor) {
        if (actor == null || actor.organizationId() == null || actor.role() == null
                || !Set.of(UserRole.MANUFACTURER_ADMIN, UserRole.DISTRIBUTOR_ADMIN).contains(actor.role())) {
            throw new ApiException(ErrorCode.ACCESS_DENIED);
        }
    }

    private static void requireOrganizationAdmin(AuthenticatedUser actor) {
        requireOrganization(actor);
    }

    private static void requirePlatformAdmin(AuthenticatedUser actor) {
        if (actor == null || actor.role() != UserRole.SUPER_ADMIN) throw new ApiException(ErrorCode.ACCESS_DENIED);
    }
}
