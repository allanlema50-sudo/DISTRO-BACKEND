package com.example.distrobackend.Domain.entity;

import com.example.distrobackend.Domain.enums.CustomerOrderReconciliationStatus;
import com.example.distrobackend.Domain.enums.OrderStatus;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.annotations.UpdateTimestamp;
import org.hibernate.type.SqlTypes;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@Entity
@Table(name = "orders", indexes = {
        @Index(name = "idx_order_customer", columnList = "customer_id"),
        @Index(name = "idx_order_org", columnList = "organization_id"),
        @Index(name = "idx_order_status", columnList = "status"),
        @Index(name = "idx_order_pending_expiry", columnList = "status,reservation_expires_at")
})
@Getter
@Setter
@NoArgsConstructor
public class Order {

    @Id
    @GeneratedValue
    @JdbcTypeCode(SqlTypes.UUID)
    private UUID id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "customer_id", nullable = false)
    private User customer;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "organization_id", nullable = false)
    private Organization organization;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 30)
    private OrderStatus status = OrderStatus.PENDING;


    @Column(name = "order_number", nullable = false, unique = true, length = 30)
    private String orderNumber;

    @Column(name = "delivery_address", columnDefinition = "TEXT")
    private String deliveryAddress;

    @Column(name = "delivery_lat")
    private Double deliveryLat;

    @Column(name = "delivery_lng")
    private Double deliveryLng;

    @Column(name = "subtotal_amount", nullable = false, precision = 12, scale = 2)
    private BigDecimal subtotalAmount = BigDecimal.ZERO;

    @Column(name = "delivery_fee", nullable = false, precision = 12, scale = 2)
    private BigDecimal deliveryFee = BigDecimal.ZERO;

    @Column(name = "total_amount", nullable = false, precision = 12, scale = 2)
    private BigDecimal totalAmount = BigDecimal.ZERO;

    @Column(name = "package_count", nullable = false)
    private int packageCount = 0;

    @Column(name = "cancellation_reason", columnDefinition = "TEXT")
    private String cancellationReason;

    @Column(name = "placed_at", nullable = false)
    private OffsetDateTime placedAt;

    /** Deadline for an unpaid stock reservation. */
    @Column(name = "reservation_expires_at")
    private OffsetDateTime reservationExpiresAt;

    @Column(name = "confirmed_at")
    private OffsetDateTime confirmedAt;

    @Column(name = "delivered_at")
    private OffsetDateTime deliveredAt;

    @Enumerated(EnumType.STRING)
    @Column(name = "reconciliation_status", length = 20)
    private CustomerOrderReconciliationStatus reconciliationStatus;

    @Column(name = "platform_fee_rate_percent", precision = 6, scale = 3)
    private BigDecimal platformFeeRatePercent;

    @Column(name = "platform_fee_rule_id")
    @JdbcTypeCode(SqlTypes.UUID)
    private UUID platformFeeRuleId;

    @Column(name = "platform_fee_amount", precision = 19, scale = 2)
    private BigDecimal platformFeeAmount;

    @Column(name = "delivery_email_status", nullable = false, length = 20)
    private String deliveryEmailStatus = "NOT_REQUESTED";

    @Column(name = "delivery_email_sent_at")
    private OffsetDateTime deliveryEmailSentAt;

    @Column(name = "delivery_email_error", length = 500)
    private String deliveryEmailError;

    @Column(name = "cancelled_at")
    private OffsetDateTime cancelledAt;

    @OneToMany(mappedBy = "order", cascade = CascadeType.ALL, orphanRemoval = true)
    private List<OrderItem> orderItems = new ArrayList<>();

    @OneToMany(mappedBy = "order", cascade = CascadeType.ALL, orphanRemoval = true)
    private List<OrderStatusHistory> statusHistory = new ArrayList<>();

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    private OffsetDateTime createdAt;

    @UpdateTimestamp
    @Column(name = "updated_at", nullable = false)
    private OffsetDateTime updatedAt;

    @Version
    @Column(name = "version", nullable = false)
    private long version;

    // Convenience methods for bi-directional relationships
    public void addOrderItem(OrderItem item) {
        orderItems.add(item);
        item.setOrder(this);
    }

    public void addStatusHistory(OrderStatusHistory history) {
        statusHistory.add(history);
        history.setOrder(this);
    }
}
