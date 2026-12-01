package com.example.distrobackend.service;

import com.example.distrobackend.Domain.entity.CustomerOrderShare;
import com.example.distrobackend.Domain.entity.Order;
import com.example.distrobackend.Domain.entity.Organization;
import com.example.distrobackend.Domain.entity.Payment;
import com.example.distrobackend.Domain.entity.User;
import com.example.distrobackend.Domain.enums.DriverApprovalStatus;
import com.example.distrobackend.Domain.enums.UserRole;
import com.example.distrobackend.Domain.enums.UserStatus;
import com.example.distrobackend.Exception.ApiException;
import com.example.distrobackend.Domain.enums.CustomerOrderReconciliationStatus;
import com.example.distrobackend.Domain.enums.CustomerShareStatus;
import com.example.distrobackend.Domain.enums.CustomerShareType;
import com.example.distrobackend.repository.CustomerDeliveryIssueRepository;
import com.example.distrobackend.repository.CustomerOrderProviderChargeRepository;
import com.example.distrobackend.repository.CustomerOrderShareRepository;
import com.example.distrobackend.repository.OrderRepository;
import com.example.distrobackend.repository.UserRepository;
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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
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
    private final UserRepository userRepository = mock(UserRepository.class);
    private CustomerOrderReconciliationService service;

    @BeforeEach
    void setUp() {
        service = new CustomerOrderReconciliationService(
                orderRepository, shareRepository, issueRepository, chargeRepository,
                userRepository, ledger);
        ReflectionTestUtils.setField(service, "enabled", true);
        ReflectionTestUtils.setField(service, "feeRatePercent", new BigDecimal("3.00"));
        ReflectionTestUtils.setField(service, "inspectionHours", 24L);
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
    void verifiedPaymentHoldsTheMoneyAndDoesNotCreditTheDistributorYet() {
        Order order = paidOrder();
        Payment payment = payment(order);
        when(orderRepository.findByIdWithOwnershipForUpdate(order.getId())).thenReturn(Optional.of(order));
        when(shareRepository.findByOrder_Id(order.getId())).thenReturn(List.of());
        when(ledger.recordCustomerOrderPlatformHold(payment.getId(), new BigDecimal("8500.00"), "KES")).thenReturn(true);

        service.captureVerifiedCustomerPayment(order, payment);
        service.captureVerifiedCustomerPayment(order, payment);

        verify(ledger, times(1)).recordCustomerOrderPlatformHold(payment.getId(), new BigDecimal("8500.00"), "KES");
        verify(ledger).recordCustomerOrderPlatformFee(order.getId(), new BigDecimal("240.00"), "KES");
        verify(ledger, never()).recordCustomerOrderCapture(any(), any(), any(), any());
        ArgumentCaptor<CustomerOrderShare> shares = ArgumentCaptor.forClass(CustomerOrderShare.class);
        verify(shareRepository, times(2)).save(shares.capture());
        assertEquals(new BigDecimal("7760.00"), shares.getAllValues().get(0).getAmount());
        assertEquals(CustomerShareStatus.PENDING, shares.getAllValues().get(0).getStatus());
        assertEquals(new BigDecimal("500.00"), shares.getAllValues().get(1).getAmount());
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
                eq(goods.getId()), eq(distributor), eq(new BigDecimal("7760.00")), eq("KES"));
        verify(ledger).recordCustomerOrderDeliveryCleared(
                eq(delivery.getId()), eq(distributor), eq(new BigDecimal("500.00")), eq("KES"));
        assertEquals(CustomerShareStatus.CLEARED, goods.getStatus());
        assertEquals(CustomerShareStatus.CLEARED, delivery.getStatus());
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

    private static Order paidOrder() {
        Organization organization = new Organization();
        organization.setId(UUID.randomUUID());
        organization.setName("TEST-Distributor");
        Order order = new Order();
        order.setId(UUID.randomUUID());
        order.setOrganization(organization);
        order.setSubtotalAmount(new BigDecimal("8000.00"));
        order.setDeliveryFee(new BigDecimal("500.00"));
        order.setTotalAmount(new BigDecimal("8500.00"));
        return order;
    }

    private static Payment payment(Order order) {
        Payment payment = new Payment();
        payment.setId(UUID.randomUUID());
        payment.setOrder(order);
        payment.setAmount(new BigDecimal("8500.00"));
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
