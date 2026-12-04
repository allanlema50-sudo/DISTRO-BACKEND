package com.example.distrobackend.Domain.entity;
import com.example.distrobackend.Domain.enums.SupplierSettlementStatus;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.UUID;
import com.example.distrobackend.Domain.enums.PaymentProvider;
@Entity
@Table(name="supplier_settlements", indexes=@Index(name="idx_supplier_settlement_supplier_status", columnList="supplier_organization_id,status"))
@Getter @Setter @NoArgsConstructor
public class SupplierSettlement {
 @Id @GeneratedValue @JdbcTypeCode(SqlTypes.UUID) private UUID id;
 @OneToOne(fetch=FetchType.LAZY) @JoinColumn(name="payment_allocation_id", unique=true) private PaymentAllocation allocation;
 @OneToOne(fetch=FetchType.LAZY) @JoinColumn(name="customer_order_share_id", unique=true) private CustomerOrderShare customerOrderShare;
 @ManyToOne(fetch=FetchType.LAZY, optional=false) @JoinColumn(name="supplier_organization_id", nullable=false) private Organization supplierOrganization;
 @ManyToOne(fetch=FetchType.LAZY) @JoinColumn(name="beneficiary_id") private PayoutBeneficiary beneficiary;
 @ManyToOne(fetch=FetchType.LAZY) @JoinColumn(name="settlement_batch_id") private SettlementBatch settlementBatch;
 @Enumerated(EnumType.STRING) @Column(name="provider", length=20) private PaymentProvider provider;
 @Column(name="provider_mode", length=8) private String providerMode;
 @Enumerated(EnumType.STRING) @Column(name="status", nullable=false, length=20) private SupplierSettlementStatus status=SupplierSettlementStatus.PENDING;
 @Column(name="amount", nullable=false, precision=14, scale=2) private BigDecimal amount;
 @Column(name="currency", nullable=false, length=3) private String currency="KES";
 @Column(name="payout_reference", unique=true, length=120) private String payoutReference;
 @Column(name="provider_transfer_code", length=120) private String providerTransferCode;
 @Column(name="payout_attempts", nullable=false) private int payoutAttempts;
 @Column(name="last_attempt_at") private OffsetDateTime lastAttemptAt;
 @Column(name="last_status_check_at") private OffsetDateTime lastStatusCheckAt;
 @Column(name="failure_reason", columnDefinition="TEXT") private String failureReason;
 @Column(name="demo", nullable=false) private boolean demo;
 @Column(name="note", columnDefinition="TEXT") private String note;

 @Column(name="settled_at") private OffsetDateTime settledAt;
 @CreationTimestamp @Column(name="created_at", nullable=false, updatable=false) private OffsetDateTime createdAt;
 @UpdateTimestamp @Column(name="updated_at", nullable=false) private OffsetDateTime updatedAt;
 @Version @Column(name="version", nullable=false) private long version;

 public PaymentProvider getCollectionProvider() {
  if (allocation != null && allocation.getPayment() != null) return allocation.getPayment().getProvider();
  return customerOrderShare == null ? null : customerOrderShare.getProvider();
 }

 public String getCollectionProviderMode() {
  if (allocation != null) {
   if (allocation.getProviderMode() != null) return allocation.getProviderMode();
   return allocation.getPayment() == null ? null : allocation.getPayment().getProviderMode();
  }
  return customerOrderShare == null ? null : customerOrderShare.getProviderMode();
 }

 public UUID getSourceId() {
  return allocation != null ? allocation.getId()
          : customerOrderShare == null ? null : customerOrderShare.getId();
 }

 public String getSourceType() {
  return allocation != null ? "PURCHASE_ORDER_ALLOCATION"
          : customerOrderShare != null ? "CUSTOMER_ORDER_SHARE" : "UNKNOWN";
 }
}
