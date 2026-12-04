package com.example.distrobackend.service;

import com.example.distrobackend.Domain.entity.CustomerOrderShare;
import com.example.distrobackend.Domain.entity.Order;
import com.example.distrobackend.Domain.entity.Organization;
import com.example.distrobackend.Domain.entity.Payment;
import com.example.distrobackend.Domain.entity.SupplierSettlement;
import com.example.distrobackend.Domain.entity.User;
import com.example.distrobackend.Domain.enums.DriverApprovalStatus;
import com.example.distrobackend.Domain.enums.UserRole;
import com.example.distrobackend.Domain.enums.UserStatus;
import com.example.distrobackend.Exception.ApiException;
import com.example.distrobackend.Domain.enums.CustomerOrderReconciliationStatus;
import com.example.distrobackend.Domain.enums.CustomerShareStatus;
import com.example.distrobackend.Domain.enums.CustomerShareType;
import com.example.distrobackend.Domain.enums.PaymentProvider;
import com.example.distrobackend.Domain.enums.SupplierSettlementStatus;
import com.example.distrobackend.repository.CustomerDeliveryIssueRepository;
import com.example.distrobackend.repository.CustomerOrderProviderChargeRepository;
import com.example.distrobackend.repository.CustomerOrderShareRepository;
import com.example.distrobackend.repository.OrderRepository;
import com.example.distrobackend.repository.UserRepository;
import com.example.distrobackend.repository.SupplierSettlementRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CustomerOrderReconciliationServiceTest {
    private final OrderRepository orderRepository = mock(OrderRepository.class);
    private final CustomerOrderShareRepository shareRepository = mock(CustomerOrderShareRepository.class);
    private final CustomerDeliveryIssueRepository issueRepository = mock(CustomerDeliveryIssueRepository.class);
    private final CustomerOrderProviderChargeRepository chargeRepository = mock(CustomerOrderProviderChargeRepository.class);
    private final FinancialLedgerService ledger = mock(FinancialLedgerService.class);
    private final CommissionRuleService commissionRules = mock(CommissionRuleService.class);
    private final UserRepository userRepository = mock(UserRepository.class);
    private final SupplierSettlementRepository settlementRepository = mock(SupplierSettlementRepository.class);
    private CustomerOrderReconciliationService service;

    @BeforeEach
    void setUp() {
        service = new CustomerOrderReconciliationService(
                orderRepository, shareRepository, issueRepository, chargeRepository,
                userRepository, ledger, commissionRules, settlementRepository);
        ReflectionTestUtils.setField(service, "enabled", true);
        ReflectionTestUtils.setField(service, "inspectionHours", 24L);
        org.mockito.Mockito.lenient().when(commissionRules.resolve(any(), any(), any())).thenReturn(
                new CommissionRuleService.CommissionDecision(UUID.randomUUID(),
                        new BigDecimal("3.00"), BigDecimal.ZERO, "KES"));
    }

    @Test
    void ownDriverSplitIs240ToMyDistroAnd8260ToTheDistributor() {
        CustomerOrderShareMath.Split split = CustomerOrderShareMath.split(
                new BigDecimal("8000.00"), new BigDecimal("500.00"), new BigDecimal("3.00"), 2);
        assertEquals(new BigDecimal("240.00"), split.fee());
        assertEquals(new BigDecimal("7760.00"), split.goodsShare());
        assertEquals(new BigDecimal("500.00"), split.delivery());
        assertEquals(new BigDecimal("8500.00"), split.paid());
        assertEquals(new BigDecimal("8260.00"), split.goodsShare().add(split.delivery()));
    }

    @Test
    void verifiedPaymentKeepsDistributorGoodsShareHeldUntilDeliveryInspectionCompletes() {
        Order order = paidOrder();
        Payment payment = payment(order);
        when(orderRepository.findByIdWithOwnershipForUpdate(order.getId())).thenReturn(Optional.of(order));
        when(shareRepository.findByOrder_Id(order.getId())).thenReturn(List.of());
        when(shareRepository.save(any(CustomerOrderShare.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(ledger.recordCustomerOrderPlatformHold(payment.getId(), new BigDecimal("8500.00"),
                BigDecimal.ZERO, "KES", payment.getProvider(), "UNKNOWN", false)).thenReturn(true);

        service.captureVerifiedCustomerPayment(order, payment);
        service.captureVerifiedCustomerPayment(order, payment);

        verify(ledger, times(1)).recordCustomerOrderPlatformHold(payment.getId(), new BigDecimal("8500.00"),
                BigDecimal.ZERO, "KES", payment.getProvider(), "UNKNOWN", false);
        verify(ledger).recordCustomerOrderPlatformFee(eq(order.getId()), eq(new BigDecimal("240.00")), eq("KES"),
                any(), eq(payment.getProvider()), eq("UNKNOWN"), eq(false));
        verify(ledger, never()).recordCustomerOrderShareCleared(
                any(), any(), any(), any(), any(), any(), anyBoolean());
        verify(ledger, never()).recordCustomerOrderCapture(any(), any(), any(), any());
        ArgumentCaptor<CustomerOrderShare> shares = ArgumentCaptor.forClass(CustomerOrderShare.class);
        verify(shareRepository, times(2)).save(shares.capture());
        assertEquals(new BigDecimal("7760.00"), shares.getAllValues().get(0).getAmount());
        assertEquals(CustomerShareStatus.PENDING, shares.getAllValues().get(0).getStatus());
        assertEquals(new BigDecimal("500.00"), shares.getAllValues().get(1).getAmount());
        assertEquals(CustomerShareStatus.PENDING, shares.getAllValues().get(1).getStatus());
        assertEquals(CustomerOrderReconciliationStatus.RECONCILED, order.getReconciliationStatus());
        assertEquals(new BigDecimal("3.00"), order.getPlatformFeeRatePercent());
    }

    @Test
    void heldOrderDoesNotClear() {
        Order order = paidOrder();
        order.setDeliveredAt(OffsetDateTime.now().minusHours(25));
        CustomerOrderShare goods = share(order, CustomerShareType.GOODS, new BigDecimal("7760.00"));
        when(shareRepository.findByStatusWithOrder(CustomerShareStatus.PENDING)).thenReturn(List.of(goods));
        when(issueRepository.existsByOrder_IdAndStatus(order.getId(), "OPEN")).thenReturn(true);

        assertEquals(0, service.clearDueShares(OffsetDateTime.now()));
        verify(ledger, never()).recordCustomerOrderShareCleared(any(), any(), any(), any());
    }

    @Test
    void clearingWaitsUntil24HoursAfterDelivery() {
        Order order = paidOrder();
        order.setDeliveredAt(OffsetDateTime.now().minusHours(23));
        Organization distributor = order.getOrganization();
        CustomerOrderShare goods = share(order, CustomerShareType.GOODS, new BigDecimal("7760.00"));
        CustomerOrderShare delivery = share(order, CustomerShareType.DELIVERY, new BigDecimal("500.00"));
        delivery.setOrganization(distributor);
        when(shareRepository.findByStatusWithOrder(CustomerShareStatus.PENDING)).thenReturn(List.of(goods, delivery));
        when(issueRepository.existsByOrder_IdAndStatus(order.getId(), "OPEN")).thenReturn(false);

        assertEquals(0, service.clearDueShares(OffsetDateTime.now()));

        order.setDeliveredAt(OffsetDateTime.now().minusHours(25));
        assertEquals(2, service.clearDueShares(OffsetDateTime.now()));
        verify(ledger).recordCustomerOrderShareCleared(
                eq(goods.getId()), eq(distributor), eq(new BigDecimal("7760.00")), eq("KES"),
                isNull(), isNull(), eq(false));
        verify(ledger).recordCustomerOrderDeliveryCleared(
                eq(delivery.getId()), eq(distributor), eq(new BigDecimal("500.00")), eq("KES"),
                isNull(), isNull(), eq(false));
        assertEquals(CustomerShareStatus.CLEARED, goods.getStatus());
        assertEquals(CustomerShareStatus.CLEARED, delivery.getStatus());
    }

    @Test
    void clearingProviderFundedOrganizationSharesCreatesOneSettlementSourcePerShare() {
        Order order = paidOrder();
        order.setDeliveredAt(OffsetDateTime.now().minusHours(25));
        CustomerOrderShare goods = share(order, CustomerShareType.GOODS, new BigDecimal("7760.00"));
        goods.setProvider(PaymentProvider.DARAJA);
        goods.setProviderMode("TEST");
        when(shareRepository.findByStatusWithOrder(CustomerShareStatus.PENDING)).thenReturn(List.of(goods));
        when(issueRepository.existsByOrder_IdAndStatus(order.getId(), "OPEN")).thenReturn(false);

        assertEquals(1, service.clearDueShares(OffsetDateTime.now()));

        ArgumentCaptor<SupplierSettlement> settlement = ArgumentCaptor.forClass(SupplierSettlement.class);
        verify(settlementRepository).save(settlement.capture());
        assertEquals(goods, settlement.getValue().getCustomerOrderShare());
        assertNull(settlement.getValue().getAllocation());
        assertEquals(order.getOrganization(), settlement.getValue().getSupplierOrganization());
        assertEquals(PaymentProvider.DARAJA, settlement.getValue().getProvider());
        assertEquals("TEST", settlement.getValue().getProviderMode());
        assertEquals(SupplierSettlementStatus.PENDING, settlement.getValue().getStatus());
        assertEquals(new BigDecimal("7760.00"), settlement.getValue().getAmount());
    }

    @Test
    void missingDriverOrganizationIsNotTreatedAsMyDistro() {
        User driver = new User();
        driver.setId(UUID.randomUUID());
        driver.setRole(UserRole.DRIVER);
        driver.setStatus(UserStatus.INVITED);
        driver.setDriverApprovalStatus(DriverApprovalStatus.PENDING_REVIEW);
        when(userRepository.findWithOrganizationById(driver.getId())).thenReturn(Optional.of(driver));

        assertThrows(ApiException.class, () -> service.allocateDelivery(UUID.randomUUID(), driver));
        verify(shareRepository, never()).save(any());

        Order order = paidOrder();
        order.setDeliveredAt(OffsetDateTime.now().minusHours(25));
        CustomerOrderShare delivery = share(order, CustomerShareType.DELIVERY, new BigDecimal("500.00"));
        delivery.setOrganization(null);
        delivery.setPlatformDelivery(false);
        when(shareRepository.findByStatusWithOrder(CustomerShareStatus.PENDING)).thenReturn(List.of(delivery));
        when(issueRepository.existsByOrder_IdAndStatus(order.getId(), "OPEN")).thenReturn(false);

        assertEquals(0, service.clearDueShares(OffsetDateTime.now()));
        verify(ledger, never()).recordCustomerOrderDeliveryCleared(any(), any(), any(), any());
    }

    @Test
    void superAdminCanReleaseOrRefundAHoldWithoutCreditingTheDistributor() {
        Order order = paidOrder();
        CustomerOrderShare goods = share(order, CustomerShareType.GOODS, new BigDecimal("7760.00"));
        goods.setStatus(CustomerShareStatus.HELD);
        when(shareRepository.findByOrder_Id(order.getId())).thenReturn(List.of(goods));
        when(issueRepository.findByOrder_IdAndStatus(order.getId(), "OPEN")).thenReturn(List.of());
        var actor = new com.example.distrobackend.security.AuthenticatedUser(
                UUID.randomUUID(), UserRole.SUPER_ADMIN, null, null, java.time.Instant.now().plusSeconds(60));

        service.releaseHold(actor, order.getId());
        assertEquals(CustomerShareStatus.PENDING, goods.getStatus());

        goods.setStatus(CustomerShareStatus.HELD);
        service.refundHold(actor, order.getId());
        assertEquals(CustomerShareStatus.REFUNDED, goods.getStatus());
        verify(ledger, never()).recordCustomerOrderShareCleared(any(), any(), any(), any());
    }

    @Test
    void distributorDriverReceivesTheDeliveryFeeAndMyDistroKeeps240() {
        Order order = paidOrder();
        CustomerOrderShare delivery = unassignedDelivery(order, new BigDecimal("500.00"));
        User driver = verifiedDriver(order.getOrganization());
        when(userRepository.findWithOrganizationById(driver.getId())).thenReturn(Optional.of(driver));
        when(shareRepository.findByOrder_Id(order.getId())).thenReturn(List.of(
                share(order, CustomerShareType.GOODS, new BigDecimal("7760.00")), delivery));

        service.allocateDelivery(order.getId(), driver);

        assertEquals(order.getOrganization().getId(), delivery.getOrganization().getId());
        assertFalse(delivery.isPlatformDelivery());
        assertEquals(new BigDecimal("8260.00"), new BigDecimal("7760.00").add(delivery.getAmount()));
        verify(ledger, never()).recordCustomerOrderDeliveryCleared(any(), any(), any(), any());
    }

    @Test
    void myDistroDriverGivesMyDistro850AndTheDistributor4850() {
        Order order = pricedOrder(new BigDecimal("5000.00"), new BigDecimal("700.00"));
        CustomerOrderShareMath.Split split = CustomerOrderShareMath.split(
                order.getSubtotalAmount(), order.getDeliveryFee(), new BigDecimal("3.00"), 2);
        assertEquals(new BigDecimal("150.00"), split.fee());
        assertEquals(new BigDecimal("4850.00"), split.goodsShare());
        assertEquals(new BigDecimal("700.00"), split.delivery());
        assertEquals(new BigDecimal("5700.00"), split.paid());

        CustomerOrderShare delivery = unassignedDelivery(order, split.delivery());
        User driver = verifiedDriver(null);
        when(userRepository.findWithOrganizationById(driver.getId())).thenReturn(Optional.of(driver));
        when(shareRepository.findByOrder_Id(order.getId())).thenReturn(List.of(delivery));

        service.allocateDelivery(order.getId(), driver);

        assertNull(delivery.getOrganization());
        assertEquals(true, delivery.isPlatformDelivery());
        assertEquals(CustomerShareStatus.PENDING, delivery.getStatus());
        verify(ledger, never()).recordCustomerOrderDeliveryCleared(
                any(), any(), any(), any(), any(), any(), anyBoolean());
        assertEquals(new BigDecimal("850.00"), split.fee().add(split.delivery()));
    }

    @Test
    void manufacturerDriverReceives700WhileTheDistributorKeeps4850() {
        Order order = pricedOrder(new BigDecimal("5000.00"), new BigDecimal("700.00"));
        Organization manufacturer = organization("TEST-Manufacturer");
        CustomerOrderShare delivery = unassignedDelivery(order, new BigDecimal("700.00"));
        User driver = verifiedDriver(manufacturer);
        when(userRepository.findWithOrganizationById(driver.getId())).thenReturn(Optional.of(driver));
        when(shareRepository.findByOrder_Id(order.getId())).thenReturn(List.of(delivery));

        service.allocateDelivery(order.getId(), driver);

        assertEquals(manufacturer.getId(), delivery.getOrganization().getId());
        assertFalse(delivery.isPlatformDelivery());
        assertEquals(new BigDecimal("150.00"), CustomerOrderShareMath.split(
                new BigDecimal("5000.00"), new BigDecimal("700.00"), new BigDecimal("3.00"), 2).fee());
    }

    @Test
    void reassignmentBeforeClearingReplacesTheDriverAndDoesNotCreditTwice() {
        Order order = pricedOrder(new BigDecimal("5000.00"), new BigDecimal("700.00"));
        Organization manufacturer = organization("TEST-Manufacturer");
        CustomerOrderShare delivery = unassignedDelivery(order, new BigDecimal("700.00"));
        User distributorDriver = verifiedDriver(order.getOrganization());
        User manufacturerDriver = verifiedDriver(manufacturer);
        when(userRepository.findWithOrganizationById(distributorDriver.getId())).thenReturn(Optional.of(distributorDriver));
        when(userRepository.findWithOrganizationById(manufacturerDriver.getId())).thenReturn(Optional.of(manufacturerDriver));
        when(shareRepository.findByOrder_Id(order.getId())).thenReturn(List.of(delivery));

        service.allocateDelivery(order.getId(), distributorDriver);
        service.allocateDelivery(order.getId(), manufacturerDriver);
        service.allocateDelivery(order.getId(), manufacturerDriver);

        assertEquals(manufacturer.getId(), delivery.getOrganization().getId());
        assertFalse(delivery.isPlatformDelivery());
        verify(shareRepository, times(3)).save(delivery);
        verify(ledger, never()).recordCustomerOrderDeliveryCleared(any(), any(), any(), any());
    }

    @Test
    void anUnverifiedOrganizationDriverIsNotAllocated() {
        Order order = paidOrder();
        CustomerOrderShare delivery = unassignedDelivery(order, new BigDecimal("500.00"));
        User driver = verifiedDriver(order.getOrganization());
        driver.setStatus(UserStatus.INVITED);
        when(userRepository.findWithOrganizationById(driver.getId())).thenReturn(Optional.of(driver));
        when(shareRepository.findByOrder_Id(order.getId())).thenReturn(List.of(delivery));

        assertThrows(ApiException.class, () -> service.allocateDelivery(order.getId(), driver));

        assertNull(delivery.getOrganization());
        verify(shareRepository, never()).save(any());
    }

    @Test
    void halfUpRoundingLeavesTheSharesEqualToTheAmountPaid() {
        CustomerOrderShareMath.Split split = CustomerOrderShareMath.split(
                new BigDecimal("33.33"), new BigDecimal("1.10"), new BigDecimal("3.00"), 2);
        assertEquals(new BigDecimal("1.00"), split.fee());
        assertEquals(new BigDecimal("32.33"), split.goodsShare());
        assertEquals(0, split.fee().add(split.goodsShare()).add(split.delivery()).compareTo(split.paid()));
    }

    @Test
    void aLaterRateChangeDoesNotAlterAnOrderAlreadySaved() {
        Order first = pricedOrder(new BigDecimal("5000.00"), new BigDecimal("700.00"));
        capture(first);
        assertEquals(new BigDecimal("3.00"), first.getPlatformFeeRatePercent());
        assertEquals(new BigDecimal("150.00"), first.getPlatformFeeAmount());

        org.mockito.Mockito.doReturn(new CommissionRuleService.CommissionDecision(UUID.randomUUID(),
                        new BigDecimal("5.00"), BigDecimal.ZERO, "KES"))
                .when(commissionRules).resolve(any(), any(), any());
        Order second = pricedOrder(new BigDecimal("5000.00"), new BigDecimal("700.00"));
        capture(second);

        assertEquals(new BigDecimal("3.00"), first.getPlatformFeeRatePercent());
        assertEquals(new BigDecimal("150.00"), first.getPlatformFeeAmount());
        assertEquals(new BigDecimal("5.00"), second.getPlatformFeeRatePercent());
        assertEquals(new BigDecimal("250.00"), second.getPlatformFeeAmount());
    }

    @Test
    void platformFeeIncomeRemainsAfterTheOrderClears() {
        Order order = paidOrder();
        order.setPlatformFeeAmount(new BigDecimal("240.00"));
        order.setReconciliationStatus(CustomerOrderReconciliationStatus.RECONCILED);
        CustomerOrderShare delivery = share(order, CustomerShareType.DELIVERY, new BigDecimal("500.00"));
        delivery.setOrganization(null);
        delivery.setPlatformDelivery(true);
        delivery.setStatus(CustomerShareStatus.CLEARED);
        when(shareRepository.findByStatusWithOrder(CustomerShareStatus.PENDING)).thenReturn(List.of());
        when(shareRepository.findByStatusWithOrder(CustomerShareStatus.CLEARED)).thenReturn(List.of(delivery));
        when(orderRepository.findByReconciliationStatus(CustomerOrderReconciliationStatus.FAILED)).thenReturn(List.of());
        when(orderRepository.findByReconciliationStatus(CustomerOrderReconciliationStatus.RECONCILED)).thenReturn(List.of(order));
        when(issueRepository.findByStatus("OPEN")).thenReturn(List.of());
        var actor = new com.example.distrobackend.security.AuthenticatedUser(
                UUID.randomUUID(), UserRole.SUPER_ADMIN, null, null, java.time.Instant.now().plusSeconds(60));

        var summary = service.summary(actor);

        assertEquals(new BigDecimal("240.00"), summary.platformFeeIncome());
        assertEquals(new BigDecimal("500.00"), summary.deliveryIncome());
        assertEquals(new BigDecimal("0"), summary.platformFeesOnPendingOrders());
    }

    private void capture(Order order) {
        Payment payment = payment(order);
        when(orderRepository.findByIdWithOwnershipForUpdate(order.getId())).thenReturn(Optional.of(order));
        when(shareRepository.findByOrder_Id(order.getId())).thenReturn(List.of());
        when(ledger.recordCustomerOrderPlatformHold(payment.getId(), order.getTotalAmount(), BigDecimal.ZERO,
                "KES", payment.getProvider(), "UNKNOWN", false)).thenReturn(true);
        service.captureVerifiedCustomerPayment(order, payment);
    }

    private static Order paidOrder() {
        return pricedOrder(new BigDecimal("8000.00"), new BigDecimal("500.00"));
    }

    private static Order pricedOrder(BigDecimal goods, BigDecimal delivery) {
        Organization organization = organization("TEST-Distributor");
        Order order = new Order();
        order.setId(UUID.randomUUID());
        order.setOrganization(organization);
        order.setSubtotalAmount(goods);
        order.setDeliveryFee(delivery);
        order.setTotalAmount(goods.add(delivery));
        return order;
    }

    private static Organization organization(String name) {
        Organization organization = new Organization();
        organization.setId(UUID.randomUUID());
        organization.setName(name);
        return organization;
    }

    private static User verifiedDriver(Organization organization) {
        User driver = new User();
        driver.setId(UUID.randomUUID());
        driver.setRole(UserRole.DRIVER);
        driver.setStatus(UserStatus.ACTIVE);
        driver.setDriverApprovalStatus(DriverApprovalStatus.APPROVED);
        driver.setOrganization(organization);
        return driver;
    }

    private static CustomerOrderShare unassignedDelivery(Order order, BigDecimal amount) {
        CustomerOrderShare delivery = share(order, CustomerShareType.DELIVERY, amount);
        delivery.setOrganization(null);
        delivery.setPlatformDelivery(false);
        return delivery;
    }

    private static Payment payment(Order order) {
        Payment payment = new Payment();
        payment.setId(UUID.randomUUID());
        payment.setOrder(order);
        payment.setAmount(order.getTotalAmount());
        payment.setCurrency("KES");
        return payment;
    }

    private static CustomerOrderShare share(Order order, CustomerShareType type, BigDecimal amount) {
        CustomerOrderShare share = new CustomerOrderShare();
        share.setId(UUID.randomUUID());
        share.setOrder(order);
        share.setOrganization(order.getOrganization());
        share.setShareType(type);
        share.setStatus(CustomerShareStatus.PENDING);
        share.setAmount(amount);
        share.setCurrency("KES");
        return share;
    }
}
