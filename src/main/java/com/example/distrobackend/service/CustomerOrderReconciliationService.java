package com.example.distrobackend.service;

import com.example.distrobackend.Domain.entity.CustomerDeliveryIssue;
import com.example.distrobackend.Domain.entity.CustomerOrderProviderCharge;
import com.example.distrobackend.Domain.entity.CustomerOrderShare;
import com.example.distrobackend.Domain.entity.Order;
import com.example.distrobackend.Domain.entity.Organization;
import com.example.distrobackend.Domain.entity.Payment;
import com.example.distrobackend.Domain.entity.User;
import com.example.distrobackend.Domain.enums.CustomerOrderReconciliationStatus;
import com.example.distrobackend.Domain.enums.CustomerShareStatus;
import com.example.distrobackend.Domain.enums.CustomerShareType;
import com.example.distrobackend.Domain.enums.UserRole;
import com.example.distrobackend.Exception.ApiException;
import com.example.distrobackend.Exception.ErrorCode;
import com.example.distrobackend.repository.CustomerDeliveryIssueRepository;
import com.example.distrobackend.repository.CustomerOrderProviderChargeRepository;
import com.example.distrobackend.repository.CustomerOrderShareRepository;
import com.example.distrobackend.repository.OrderRepository;
import com.example.distrobackend.repository.UserRepository;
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

    @Value("${customer.order.reconciliation.enabled:false}")
    private boolean enabled;

    @Value("${customer.order.platform-fee-percent:3.00}")
    private BigDecimal feeRatePercent;

    @Value("${customer.order.inspection-hours:24}")
    private long inspectionHours;

    public boolean isEnabled() {
        return enabled;
    }

    /**
     * Flag off keeps the existing full credit to the distributor.
     * Flag on holds the money, takes the goods fee, and leaves shares pending.
     */
    @Transactional
    public void captureVerifiedCustomerPayment(Order order, Payment payment) {
        if (!enabled) {
            financialLedgerService.recordCustomerOrderCapture(
                    payment.getId(), order.getOrganization(), payment.getAmount(), payment.getCurrency());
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
        CustomerOrderShareMath.Split split = CustomerOrderShareMath.split(
                goods, delivery, feeRatePercent, 2);
        boolean posted = financialLedgerService.recordCustomerOrderPlatformHold(
                payment.getId(), split.paid(), payment.getCurrency());
        if (!posted) {
            return;
        }
        if (split.fee().signum() > 0) {
            financialLedgerService.recordCustomerOrderPlatformFee(order.getId(), split.fee(), payment.getCurrency());
        }
        saveShare(order, order.getOrganization(), CustomerShareType.GOODS, split.goodsShare(),
                feeRatePercent, payment.getCurrency());
        if (split.delivery().signum() > 0) {
            saveShare(order, null, CustomerShareType.DELIVERY, split.delivery(), null, payment.getCurrency());
        }
        if (!chargeRepository.existsByPayment_Id(payment.getId())) {
            CustomerOrderProviderCharge charge = new CustomerOrderProviderCharge();
            charge.setOrder(order);
            charge.setPayment(payment);
            charge.setCurrency(payment.getCurrency());
            charge.setAmount(null);
            charge.setPayer("UNDECIDED");
            chargeRepository.save(charge);
        }
        order.setPlatformFeeRatePercent(feeRatePercent);
        order.setPlatformFeeAmount(split.fee());
        order.setReconciliationStatus(CustomerOrderReconciliationStatus.RECONCILED);
        orderRepository.save(order);
    }

    @Transactional
    public void allocateDelivery(UUID orderId, User driver) {
        if (!enabled) {
            return;
        }
        for (CustomerOrderShare share : shareRepository.findByOrder_Id(orderId)) {
            if (share.getShareType() != CustomerShareType.DELIVERY
                    || share.getStatus() != CustomerShareStatus.PENDING) {
                continue;
            }
            Organization driverOrganization = driver == null ? null : driver.getOrganization();
            share.setOrganization(driverOrganization);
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
            for (CustomerOrderShare share : shares) {
                if (share.getShareType() == CustomerShareType.GOODS) {
                    financialLedgerService.recordCustomerOrderShareCleared(
                            share.getId(), share.getOrganization(), share.getAmount(), share.getCurrency());
                } else {
                    financialLedgerService.recordCustomerOrderDeliveryCleared(
                            share.getId(), share.getOrganization(), share.getAmount(), share.getCurrency());
                }
                share.setStatus(CustomerShareStatus.CLEARED);
                cleared++;
            }
            shareRepository.saveAll(shares);
        }
        return cleared;
    }

    @Transactional(readOnly = true)
    public CustomerOrderReconciliationSummary summary(AuthenticatedUser actor) {
        if (actor == null || actor.role() != UserRole.SUPER_ADMIN) {
            throw new ApiException(ErrorCode.ACCESS_DENIED);
        }
        Map<UUID, BigDecimal> pending = new LinkedHashMap<>();
        java.util.Set<UUID> feeCounted = new java.util.HashSet<>();
        BigDecimal platformFees = BigDecimal.ZERO;
        for (CustomerOrderShare share : shareRepository.findByStatusWithOrder(CustomerShareStatus.PENDING)) {
            if (share.getShareType() == CustomerShareType.GOODS && share.getOrganization() != null) {
                pending.merge(share.getOrganization().getId(), share.getAmount(), BigDecimal::add);
            }
            if (share.getOrder().getPlatformFeeAmount() != null && feeCounted.add(share.getOrder().getId())) {
                platformFees = platformFees.add(share.getOrder().getPlatformFeeAmount());
            }
        }
        List<UUID> failed = orderRepository.findByReconciliationStatus(CustomerOrderReconciliationStatus.FAILED)
                .stream().map(Order::getId).toList();
        List<UUID> held = issueRepository.findByStatus("OPEN").stream()
                .map(issue -> issue.getOrder().getId()).distinct().toList();
        return new CustomerOrderReconciliationSummary(enabled, feeRatePercent, platformFees, pending, failed, held);
    }

    private void saveShare(Order order, Organization organization, CustomerShareType type,
                           BigDecimal amount, BigDecimal rate, String currency) {
        CustomerOrderShare share = new CustomerOrderShare();
        share.setOrder(order);
        share.setOrganization(organization);
        share.setShareType(type);
        share.setStatus(CustomerShareStatus.PENDING);
        share.setAmount(amount);
        share.setFeeRatePercent(rate);
        share.setCurrency(currency);
        shareRepository.save(share);
    }

    public record CustomerOrderReconciliationSummary(
            boolean enabled,
            BigDecimal feeRatePercent,
            BigDecimal platformFeesOnPendingOrders,
            Map<UUID, BigDecimal> pendingGoodsByOrganization,
            List<UUID> failedOrderIds,
            List<UUID> heldOrderIds
    ) {}
}
