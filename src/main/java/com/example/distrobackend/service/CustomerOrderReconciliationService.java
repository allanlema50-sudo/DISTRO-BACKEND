package com.example.distrobackend.service;

import com.example.distrobackend.Domain.entity.CustomerDeliveryIssue;
import com.example.distrobackend.Domain.entity.CustomerOrderProviderCharge;
import com.example.distrobackend.Domain.entity.CustomerOrderShare;
import com.example.distrobackend.Domain.entity.Order;
import com.example.distrobackend.Domain.entity.Payment;
import com.example.distrobackend.Domain.entity.Organization;
import com.example.distrobackend.Domain.entity.SupplierSettlement;
import com.example.distrobackend.Domain.entity.User;
import com.example.distrobackend.Domain.enums.CustomerOrderReconciliationStatus;
import com.example.distrobackend.Domain.enums.CustomerShareStatus;
import com.example.distrobackend.Domain.enums.CustomerShareType;
import com.example.distrobackend.Domain.enums.DriverApprovalStatus;
import com.example.distrobackend.Domain.enums.UserRole;
import com.example.distrobackend.Domain.enums.UserStatus;
import com.example.distrobackend.Domain.enums.SupplierSettlementStatus;
import com.example.distrobackend.Exception.ApiException;
import com.example.distrobackend.Exception.ErrorCode;
import com.example.distrobackend.repository.CustomerDeliveryIssueRepository;
import com.example.distrobackend.repository.CustomerOrderProviderChargeRepository;
import com.example.distrobackend.repository.CustomerOrderShareRepository;
import com.example.distrobackend.repository.OrderRepository;
import com.example.distrobackend.repository.UserRepository;
import com.example.distrobackend.repository.SupplierSettlementRepository;
import com.example.distrobackend.security.AuthenticatedUser;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class CustomerOrderReconciliationService {
    private final OrderRepository orderRepository;
    private final CustomerOrderShareRepository shareRepository;
    private final CustomerDeliveryIssueRepository issueRepository;
    private final CustomerOrderProviderChargeRepository chargeRepository;
    private final UserRepository userRepository;
    private final FinancialLedgerService financialLedgerService;
    private final CommissionRuleService commissionRuleService;
    private final SupplierSettlementRepository settlementRepository;

    @Value("${customer.order.reconciliation.enabled:false}")
    private boolean enabled;

    @Value("${customer.order.inspection-hours:24}")
    private long inspectionHours;

    public boolean isEnabled() {
        return enabled;
    }

    /**
     * Flag off keeps the legacy full credit to the distributor.
     * Flag on holds the captured amount, records the seller-borne goods fee,
     * and leaves both seller and delivery shares pending until release.
     */
    @Transactional
    public void captureVerifiedCustomerPayment(Order order, Payment payment) {
        if (!enabled) {
            financialLedgerService.recordCustomerOrderCapture(
                    payment.getId(), order.getOrganization(), payment.getAmount(), payment.getCurrency(),
                    payment.getProvider(), payment.getProviderMode(),
                    payment.getProvider() == com.example.distrobackend.Domain.enums.PaymentProvider.DEMO);
            financialLedgerService.recordProviderFeeDeducted("CUSTOMER_ORDER_PAYMENT", payment.getId(),
                    payment.getProviderFeeAmount(), payment.getCurrency(), payment.getProvider(),
                    payment.getProviderMode(),
                    payment.getProvider() == com.example.distrobackend.Domain.enums.PaymentProvider.DEMO);
            return;
        }
        reconcile(order.getId(), payment);
    }

    @Transactional
    public void reconcile(UUID orderId, Payment payment) {
        Order order = orderRepository.findByIdWithOwnershipForUpdate(orderId)
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Order not found"));
        if (order.getReconciliationStatus() != null || !shareRepository.findByOrder_Id(orderId).isEmpty()) {
            return;
        }
        BigDecimal goods = order.getSubtotalAmount();
        BigDecimal delivery = order.getDeliveryFee();
        BigDecimal total = order.getTotalAmount();
        if (goods == null || delivery == null || total == null
                || payment.getAmount() == null
                || goods.add(delivery).compareTo(total) != 0
                || payment.getAmount().compareTo(total) != 0) {
            order.setReconciliationStatus(CustomerOrderReconciliationStatus.FAILED);
            orderRepository.save(order);
            return;
        }
        CommissionRuleService.CommissionDecision commission = commissionRuleService.resolve(
                order.getOrganization().getType(), payment.getCurrency(),
                payment.getConfirmedAt() == null ? OffsetDateTime.now() : payment.getConfirmedAt());
        BigDecimal platformFee = goods.signum() <= 0 ? BigDecimal.ZERO
                : commission.calculate(goods, BigDecimal.ZERO).commission();
        CustomerOrderShareMath.Split split = CustomerOrderShareMath.splitWithFee(goods, delivery, platformFee, 2);
        String providerMode = payment.getProviderMode() == null ? "UNKNOWN" : payment.getProviderMode();
        BigDecimal providerFee = payment.getProviderFeeAmount() == null
                ? BigDecimal.ZERO : payment.getProviderFeeAmount();
        boolean posted = financialLedgerService.recordCustomerOrderPlatformHold(
                payment.getId(), split.paid(), providerFee, payment.getCurrency(), payment.getProvider(),
                providerMode, payment.getProvider() == com.example.distrobackend.Domain.enums.PaymentProvider.DEMO);
        if (!posted) {
            return;
        }
        if (split.fee().signum() > 0) {
            financialLedgerService.recordCustomerOrderPlatformFee(order.getId(), split.fee(), payment.getCurrency(),
                    commission.ruleId(), payment.getProvider(), providerMode,
                    payment.getProvider() == com.example.distrobackend.Domain.enums.PaymentProvider.DEMO);
        }
        saveShare(order, order.getOrganization(), CustomerShareType.GOODS,
                split.goodsShare(), commission.ratePercent(), payment.getCurrency(), payment.getProvider(), providerMode);
        // Keep the seller's goods share held just like the delivery share.
        // It becomes payable only after delivery and the inspection window,
        // or after an explicit Super Admin release of a valid hold.
        if (split.delivery().signum() > 0) {
            saveShare(order, null, CustomerShareType.DELIVERY, split.delivery(), null, payment.getCurrency(),
                    payment.getProvider(), providerMode);
        }
        if (!chargeRepository.existsByPayment_Id(payment.getId())) {
            CustomerOrderProviderCharge charge = new CustomerOrderProviderCharge();
            charge.setOrder(order);
            charge.setPayment(payment);
            charge.setCurrency(payment.getCurrency());
            charge.setAmount(payment.getProviderFeeAmount());
            charge.setPayer("PLATFORM");
            charge.setProvider(payment.getProvider());
            charge.setProviderMode(providerMode);
            charge.setCalculationSource(payment.getProviderFeeAmount() == null
                    ? "NOT_REPORTED" : "PROVIDER_REPORTED");
            chargeRepository.save(charge);
        }
        order.setPlatformFeeRatePercent(commission.ratePercent());
        order.setPlatformFeeRuleId(commission.ruleId());
        order.setPlatformFeeAmount(split.fee());
        order.setReconciliationStatus(CustomerOrderReconciliationStatus.RECONCILED);
        orderRepository.save(order);
    }

    /**
     * One customer payment covers every distributor in the cart. The platform
     * holds the total, takes the goods fee from each distributor, and leaves
     * that distributor's delivery fee pending until a driver is assigned.
     * A MyDistro hired driver keeps the delivery fee on the platform.
     */
    @Transactional
    public void reconcileCart(Payment payment, List<Order> orders) {
        if (payment == null || orders == null || orders.isEmpty()) {
            return;
        }
        BigDecimal expected = BigDecimal.ZERO;
        for (Order order : orders) {
            if (order.getTotalAmount() == null) {
                return;
            }
            expected = expected.add(order.getTotalAmount());
        }
        if (payment.getAmount() == null || payment.getAmount().compareTo(expected) != 0) {
            for (Order order : orders) {
                order.setReconciliationStatus(CustomerOrderReconciliationStatus.FAILED);
                orderRepository.save(order);
            }
            return;
        }
        String providerMode = payment.getProviderMode() == null ? "UNKNOWN" : payment.getProviderMode();
        boolean simulated = payment.getProvider() == com.example.distrobackend.Domain.enums.PaymentProvider.DEMO;
        BigDecimal providerFee = payment.getProviderFeeAmount() == null
                ? BigDecimal.ZERO : payment.getProviderFeeAmount();
        if (!financialLedgerService.recordCustomerOrderPlatformHold(
                payment.getId(), payment.getAmount(), providerFee, payment.getCurrency(),
                payment.getProvider(), providerMode, simulated)) {
            return;
        }
        if (!chargeRepository.existsByPayment_Id(payment.getId())) {
            CustomerOrderProviderCharge charge = new CustomerOrderProviderCharge();
            charge.setOrder(orders.get(0));
            charge.setPayment(payment);
            charge.setCurrency(payment.getCurrency());
            charge.setAmount(payment.getProviderFeeAmount());
            charge.setPayer("PLATFORM");
            charge.setProvider(payment.getProvider());
            charge.setProviderMode(providerMode);
            charge.setCalculationSource(payment.getProviderFeeAmount() == null
                    ? "NOT_REPORTED" : "PROVIDER_REPORTED");
            chargeRepository.save(charge);
        }
        for (Order order : orders) {
            if (order.getReconciliationStatus() != null || !shareRepository.findByOrder_Id(order.getId()).isEmpty()) {
                continue;
            }
            if (order.getSubtotalAmount() == null || order.getDeliveryFee() == null) {
                order.setReconciliationStatus(CustomerOrderReconciliationStatus.FAILED);
                orderRepository.save(order);
                continue;
            }
            CommissionRuleService.CommissionDecision commission = commissionRuleService.resolve(
                    order.getOrganization().getType(), payment.getCurrency(),
                    payment.getConfirmedAt() == null ? order.getCreatedAt() : payment.getConfirmedAt());
            BigDecimal goods = order.getSubtotalAmount();
            BigDecimal fee = goods.signum() <= 0 ? BigDecimal.ZERO
                    : commission.calculate(goods, BigDecimal.ZERO).commission();
            CustomerOrderShareMath.Split split = CustomerOrderShareMath.splitWithFee(
                    goods, order.getDeliveryFee(), fee, 2);
            if (split.fee().signum() > 0) {
                financialLedgerService.recordCustomerOrderPlatformFee(order.getId(), split.fee(), payment.getCurrency(),
                        commission.ruleId(), payment.getProvider(), providerMode, simulated);
            }
            CustomerOrderShare goodsShare = saveShare(order, order.getOrganization(), CustomerShareType.GOODS,
                    split.goodsShare(), commission.ratePercent(), payment.getCurrency(), payment.getProvider(), providerMode);
            goodsShare.setStatus(CustomerShareStatus.CLEARED);
            shareRepository.save(goodsShare);
            financialLedgerService.recordCustomerOrderShareCleared(
                    goodsShare.getId(), order.getOrganization(), split.goodsShare(), payment.getCurrency(),
                    payment.getProvider(), providerMode, simulated);
            if (split.delivery().signum() > 0) {
                saveShare(order, null, CustomerShareType.DELIVERY, split.delivery(), null,
                        payment.getCurrency(), payment.getProvider(), providerMode);
            }
            order.setPlatformFeeRatePercent(commission.ratePercent());
            order.setPlatformFeeRuleId(commission.ruleId());
            order.setPlatformFeeAmount(split.fee());
            order.setReconciliationStatus(CustomerOrderReconciliationStatus.RECONCILED);
            orderRepository.save(order);
        }
    }

    @Transactional
    public void allocateDelivery(UUID orderId, User driver) {
        if (!enabled || driver == null || driver.getId() == null) {
            return;
        }
        User loaded = userRepository.findWithOrganizationById(driver.getId())
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Driver not found"));
        boolean verifiedDriver = loaded.getRole() == UserRole.DRIVER
                && loaded.getStatus() == UserStatus.ACTIVE
                && loaded.getDriverApprovalStatus() == DriverApprovalStatus.APPROVED;
        if (!verifiedDriver) {
            throw new ApiException(ErrorCode.CONFLICT,
                    "This driver is not verified, so the delivery fee cannot be allocated");
        }
        // A missing organization is a MyDistro pool driver only after the record
        // above is verified. Any other missing organization stays unallocated.
        boolean explicitPoolDriver = loaded.getOrganization() == null;
        for (CustomerOrderShare share : shareRepository.findByOrder_Id(orderId)) {
            if (share.getShareType() != CustomerShareType.DELIVERY
                    || share.getStatus() != CustomerShareStatus.PENDING) {
                continue;
            }
            share.setOrganization(explicitPoolDriver ? null : loaded.getOrganization());
            share.setPlatformDelivery(explicitPoolDriver);
            // Assignment only identifies who is eligible for this share. It
            // never releases money; delivery and the inspection window do.
            shareRepository.save(share);
        }
    }

    @Transactional(readOnly = true)
    public void requireFulfilmentAllowed(Order order) {
        if (order.getReconciliationStatus() == CustomerOrderReconciliationStatus.FAILED) {
            throw new ApiException(ErrorCode.CONFLICT,
                    "This order cannot be packed or dispatched until payment reconciliation succeeds");
        }
        if (order.getReconciliationStatus() != CustomerOrderReconciliationStatus.RECONCILED) {
            return;
        }
        boolean held = shareRepository.findByOrder_Id(order.getId()).stream()
                .anyMatch(share -> share.getStatus() == CustomerShareStatus.HELD);
        if (held || issueRepository.existsByOrder_IdAndStatus(order.getId(), "OPEN")) {
            throw new ApiException(ErrorCode.CONFLICT, "This order is on hold");
        }
    }

    @Transactional
    public void reportIssue(AuthenticatedUser actor, UUID orderId, String reason, String note) {
        if (actor == null || actor.role() != UserRole.CUSTOMER) {
            throw new ApiException(ErrorCode.ACCESS_DENIED);
        }
        Order order = orderRepository.findByIdWithOwnershipForUpdate(orderId)
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Order not found"));
        if (order.getCustomer() == null || !actor.userId().equals(order.getCustomer().getId())) {
            throw new ApiException(ErrorCode.ACCESS_DENIED);
        }
        if (order.getReconciliationStatus() != CustomerOrderReconciliationStatus.RECONCILED) {
            throw new ApiException(ErrorCode.CONFLICT, "This order has no open reconciliation to hold");
        }
        if (order.getDeliveredAt() == null
                || OffsetDateTime.now().isAfter(order.getDeliveredAt().plusHours(inspectionHours))) {
            throw new ApiException(ErrorCode.CONFLICT, "The inspection window for this order is closed");
        }
        List<CustomerOrderShare> shares = shareRepository.findByOrder_Id(orderId);
        if (shares.stream().noneMatch(share -> share.getStatus() == CustomerShareStatus.PENDING)) {
            throw new ApiException(ErrorCode.CONFLICT, "This order can no longer be held");
        }
        for (CustomerOrderShare share : shares) {
            if (share.getStatus() == CustomerShareStatus.PENDING) {
                share.setStatus(CustomerShareStatus.HELD);
            }
        }
        shareRepository.saveAll(shares);
        CustomerDeliveryIssue issue = new CustomerDeliveryIssue();
        issue.setOrder(order);
        issue.setReportedBy(userRepository.getReferenceById(actor.userId()));
        issue.setReason(reason == null || reason.isBlank() ? "OTHER" : reason.trim());
        issue.setNote(note == null ? null : note.trim());
        issue.setStatus("OPEN");
        issueRepository.save(issue);
    }

    @Transactional
    public void releaseHold(AuthenticatedUser actor, UUID orderId) {
        requireSuperAdmin(actor);
        List<CustomerOrderShare> shares = heldShares(orderId);
        for (CustomerOrderShare share : shares) {
            share.setStatus(CustomerShareStatus.PENDING);
        }
        shareRepository.saveAll(shares);
        closeOpenIssues(orderId);
    }

    @Transactional
    public void refundHold(AuthenticatedUser actor, UUID orderId) {
        requireSuperAdmin(actor);
        List<CustomerOrderShare> shares = shareRepository.findByOrder_Id(orderId);
        if (shares.isEmpty()) {
            throw new ApiException(ErrorCode.CONFLICT, "This order has no reconciliation shares");
        }
        if (shares.stream().anyMatch(share -> share.getStatus() == CustomerShareStatus.CLEARED)) {
            throw new ApiException(ErrorCode.CONFLICT, "A cleared share cannot be refunded here");
        }
        for (CustomerOrderShare share : shares) {
            share.setStatus(CustomerShareStatus.REFUNDED);
        }
        shareRepository.saveAll(shares);
        closeOpenIssues(orderId);
    }

    private void closeOpenIssues(UUID orderId) {
        for (CustomerDeliveryIssue issue : issueRepository.findByOrder_IdAndStatus(orderId, "OPEN")) {
            issue.setStatus("RELEASED");
        }
    }

    private List<CustomerOrderShare> heldShares(UUID orderId) {
        List<CustomerOrderShare> shares = shareRepository.findByOrder_Id(orderId).stream()
                .filter(share -> share.getStatus() == CustomerShareStatus.HELD)
                .toList();
        if (shares.isEmpty()) {
            throw new ApiException(ErrorCode.CONFLICT, "This order is not on hold");
        }
        return shares;
    }

    private static void requireSuperAdmin(AuthenticatedUser actor) {
        if (actor == null || actor.role() != UserRole.SUPER_ADMIN) {
            throw new ApiException(ErrorCode.ACCESS_DENIED);
        }
    }

    @Transactional
    public int clearDueShares(OffsetDateTime now) {
        if (!enabled) {
            return 0;
        }
        Map<UUID, List<CustomerOrderShare>> byOrder = new LinkedHashMap<>();
        for (CustomerOrderShare share : shareRepository.findByStatusWithOrder(CustomerShareStatus.PENDING)) {
            byOrder.computeIfAbsent(share.getOrder().getId(), ignored -> new ArrayList<>()).add(share);
        }
        int cleared = 0;
        for (List<CustomerOrderShare> shares : byOrder.values()) {
            Order order = shares.get(0).getOrder();
            if (order.getDeliveredAt() == null
                    || now.isBefore(order.getDeliveredAt().plusHours(inspectionHours))) {
                continue;
            }
            if (issueRepository.existsByOrder_IdAndStatus(order.getId(), "OPEN")
                    || shares.stream().anyMatch(share -> share.getStatus() == CustomerShareStatus.HELD)) {
                continue;
            }
            boolean deliveryUnassigned = shares.stream().anyMatch(share ->
                    share.getShareType() == CustomerShareType.DELIVERY
                            && !share.isPlatformDelivery()
                            && share.getOrganization() == null);
            if (deliveryUnassigned) {
                continue;
            }
            for (CustomerOrderShare share : shares) {
                if (share.getShareType() == CustomerShareType.GOODS) {
                    financialLedgerService.recordCustomerOrderShareCleared(
                            share.getId(), share.getOrganization(), share.getAmount(), share.getCurrency(),
                            share.getProvider(), share.getProviderMode(), "DEMO".equals(share.getProviderMode()));
                } else if (share.isPlatformDelivery()) {
                    financialLedgerService.recordCustomerOrderDeliveryCleared(
                            share.getId(), null, share.getAmount(), share.getCurrency(), share.getProvider(),
                            share.getProviderMode(), "DEMO".equals(share.getProviderMode()));
                } else {
                    financialLedgerService.recordCustomerOrderDeliveryCleared(
                            share.getId(), share.getOrganization(), share.getAmount(), share.getCurrency(),
                            share.getProvider(), share.getProviderMode(), "DEMO".equals(share.getProviderMode()));
                }
                createOrganizationSettlement(share);
                share.setStatus(CustomerShareStatus.CLEARED);
                cleared++;
            }
            shareRepository.saveAll(shares);
        }
        return cleared;
    }

    private void createOrganizationSettlement(CustomerOrderShare share) {
        if (share.getOrganization() == null || share.getProvider() == null
                || share.getProvider() == com.example.distrobackend.Domain.enums.PaymentProvider.DEMO
                || (!"TEST".equals(share.getProviderMode()) && !"LIVE".equals(share.getProviderMode()))
                || share.getAmount() == null || share.getAmount().signum() <= 0
                || settlementRepository.existsByCustomerOrderShare_Id(share.getId())) {
            return;
        }
        SupplierSettlement settlement = new SupplierSettlement();
        settlement.setCustomerOrderShare(share);
        settlement.setSupplierOrganization(share.getOrganization());
        settlement.setProvider(share.getProvider());
        settlement.setProviderMode(share.getProviderMode());
        settlement.setStatus(SupplierSettlementStatus.PENDING);
        settlement.setAmount(share.getAmount());
        settlement.setCurrency(share.getCurrency());
        settlement.setDemo(false);
        settlement.setNote("Customer-order share released after delivery inspection period");
        settlementRepository.save(settlement);
    }

    @Transactional(readOnly = true)
    public CustomerOrderReconciliationSummary summary(AuthenticatedUser actor) {
        if (actor == null || actor.role() != UserRole.SUPER_ADMIN) {
            throw new ApiException(ErrorCode.ACCESS_DENIED);
        }
        Map<UUID, BigDecimal> pending = new LinkedHashMap<>();
        Map<UUID, BigDecimal> cleared = new LinkedHashMap<>();
        java.util.Set<UUID> feeCounted = new java.util.HashSet<>();
        BigDecimal platformFees = BigDecimal.ZERO;
        BigDecimal clearedPlatformDelivery = BigDecimal.ZERO;
        for (CustomerOrderShare share : shareRepository.findByStatusWithOrder(CustomerShareStatus.PENDING)) {
            if (share.getOrganization() != null) {
                pending.merge(share.getOrganization().getId(), share.getAmount(), BigDecimal::add);
            }
            if (share.getOrder().getPlatformFeeAmount() != null && feeCounted.add(share.getOrder().getId())) {
                platformFees = platformFees.add(share.getOrder().getPlatformFeeAmount());
            }
        }
        for (CustomerOrderShare share : shareRepository.findByStatusWithOrder(CustomerShareStatus.CLEARED)) {
            if (share.isPlatformDelivery()) {
                clearedPlatformDelivery = clearedPlatformDelivery.add(share.getAmount());
            } else if (share.getOrganization() != null) {
                cleared.merge(share.getOrganization().getId(), share.getAmount(), BigDecimal::add);
            }
        }
        List<UUID> failed = orderRepository.findByReconciliationStatus(CustomerOrderReconciliationStatus.FAILED)
                .stream().map(Order::getId).toList();
        List<UUID> held = issueRepository.findByStatus("OPEN").stream()
                .map(issue -> issue.getOrder().getId()).distinct().toList();
        BigDecimal platformFeeIncome = orderRepository
                .findByReconciliationStatus(CustomerOrderReconciliationStatus.RECONCILED).stream()
                .map(Order::getPlatformFeeAmount)
                .filter(amount -> amount != null)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        return new CustomerOrderReconciliationSummary(
                enabled, commissionRuleService.defaultRatePercent(), platformFees, pending, cleared,
                clearedPlatformDelivery, failed, held,
                platformFeeIncome, clearedPlatformDelivery);
    }

    private CustomerOrderShare saveShare(Order order, Organization organization, CustomerShareType type,
                                         BigDecimal amount, BigDecimal rate, String currency,
                                         com.example.distrobackend.Domain.enums.PaymentProvider provider,
                                         String providerMode) {
        CustomerOrderShare share = new CustomerOrderShare();
        share.setOrder(order);
        share.setOrganization(organization);
        share.setShareType(type);
        share.setStatus(CustomerShareStatus.PENDING);
        share.setAmount(amount);
        share.setFeeRatePercent(rate);
        share.setCurrency(currency);
        share.setProvider(provider);
        share.setProviderMode(providerMode);
        shareRepository.save(share);
        return share;
    }

    public record CustomerOrderReconciliationSummary(
            boolean enabled,
            BigDecimal feeRatePercent,
            BigDecimal platformFeesOnPendingOrders,
            Map<UUID, BigDecimal> pendingByOrganization,
            Map<UUID, BigDecimal> clearedByOrganization,
            BigDecimal clearedPlatformDelivery,
            List<UUID> failedOrderIds,
            List<UUID> heldOrderIds,
            BigDecimal platformFeeIncome,
            BigDecimal deliveryIncome
    ) {}
}
