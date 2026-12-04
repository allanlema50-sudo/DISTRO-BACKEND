ALTER TABLE ledger_accounts DROP CONSTRAINT ck_ledger_account_type;
ALTER TABLE ledger_accounts ADD CONSTRAINT ck_ledger_account_type CHECK (
    account_type IN (
        'PROVIDER_CLEARING',
        'ORGANIZATION_PAYABLE',
        'PLATFORM_REVENUE',
        'PAYMENT_PROCESSING_PAYABLE',
        'PAYMENT_PROCESSING_EXPENSE',
        'PAYOUT_CLEARING',
        'PLATFORM_FEE_RECEIVABLE',
        'PLATFORM_CLEARING'
    )
);

ALTER TABLE orders ADD COLUMN platform_fee_rule_id UUID;
ALTER TABLE payments ADD COLUMN provider_fee_amount NUMERIC(14, 2);
ALTER TABLE checkout_payments ADD COLUMN provider_fee_amount NUMERIC(14, 2);
ALTER TABLE ledger_journals ADD COLUMN provider VARCHAR(20);
ALTER TABLE ledger_journals ADD COLUMN provider_mode VARCHAR(8);
ALTER TABLE payment_allocations ADD COLUMN provider_mode VARCHAR(8);
ALTER TABLE payment_allocations ADD COLUMN provider_fee_status VARCHAR(24) NOT NULL DEFAULT 'NOT_REPORTED';
ALTER TABLE supplier_settlements ADD COLUMN provider_mode VARCHAR(8);
ALTER TABLE customer_order_shares ADD COLUMN provider VARCHAR(20);
ALTER TABLE customer_order_shares ADD COLUMN provider_mode VARCHAR(8);
ALTER TABLE customer_order_provider_charges ADD COLUMN provider VARCHAR(20);
ALTER TABLE customer_order_provider_charges ADD COLUMN provider_mode VARCHAR(8);
ALTER TABLE customer_order_provider_charges ADD COLUMN calculation_source VARCHAR(30) NOT NULL DEFAULT 'LEGACY_UNAVAILABLE';

UPDATE customer_order_provider_charges
SET payer = 'PLATFORM'
WHERE payer = 'UNDECIDED';

UPDATE ledger_journals journal
SET provider = payment.provider,
    provider_mode = COALESCE(payment.provider_mode, 'UNKNOWN')
FROM payments payment
WHERE journal.source_type = 'CUSTOMER_ORDER_PAYMENT'
  AND journal.source_id = payment.id;

UPDATE ledger_journals journal
SET provider = checkout_payment.provider,
    provider_mode = COALESCE(checkout_payment.provider_mode,
                              CASE WHEN checkout_payment.demo THEN 'DEMO' ELSE 'UNKNOWN' END)
FROM payment_allocations allocation
JOIN checkout_payments checkout_payment ON checkout_payment.id = allocation.payment_id
WHERE journal.source_type = 'CHECKOUT_ALLOCATION'
  AND journal.source_id = allocation.id;

UPDATE payment_allocations allocation
SET provider_mode = COALESCE(checkout_payment.provider_mode,
                             CASE WHEN checkout_payment.demo THEN 'DEMO' ELSE 'UNKNOWN' END)
FROM checkout_payments checkout_payment
WHERE allocation.payment_id = checkout_payment.id;

UPDATE ledger_journals journal
SET provider = share.provider,
    provider_mode = COALESCE(share.provider_mode, 'UNKNOWN')
FROM customer_order_shares share
WHERE journal.source_type = 'CUSTOMER_ORDER_SHARE'
  AND journal.source_id = share.id;

UPDATE customer_order_shares share
SET provider = payment.provider,
    provider_mode = COALESCE(payment.provider_mode, 'UNKNOWN')
FROM orders customer_order
JOIN payments payment ON payment.order_id = customer_order.id
WHERE share.order_id = customer_order.id;

UPDATE customer_order_provider_charges charge
SET provider = payment.provider,
    provider_mode = COALESCE(payment.provider_mode, 'UNKNOWN')
FROM payments payment
WHERE charge.payment_id = payment.id;

UPDATE ledger_journals journal
SET provider = settlement.provider,
    provider_mode = COALESCE(batch.provider_mode, settlement.provider_mode, 'UNKNOWN')
FROM supplier_settlements settlement
LEFT JOIN settlement_batches batch ON batch.id = settlement.settlement_batch_id
WHERE journal.source_type = 'SUPPLIER_SETTLEMENT'
  AND journal.source_id = settlement.id;

ALTER TABLE ledger_journals ADD CONSTRAINT ck_ledger_journal_provider
    CHECK (provider IS NULL OR provider IN ('DARAJA', 'PAYSTACK', 'DEMO'));
ALTER TABLE ledger_journals ADD CONSTRAINT ck_ledger_journal_provider_mode
    CHECK (provider_mode IS NULL OR provider_mode IN ('TEST', 'LIVE', 'DEMO', 'UNKNOWN'));
ALTER TABLE payments DROP CONSTRAINT ck_payments_provider_mode;
ALTER TABLE payments ADD CONSTRAINT ck_payments_provider_mode
    CHECK (provider_mode IS NULL OR provider_mode IN ('TEST', 'LIVE', 'DEMO', 'UNKNOWN'));
ALTER TABLE checkout_payments DROP CONSTRAINT ck_checkout_payments_provider_mode;
ALTER TABLE checkout_payments ADD CONSTRAINT ck_checkout_payments_provider_mode
    CHECK (provider_mode IS NULL OR provider_mode IN ('TEST', 'LIVE', 'DEMO', 'UNKNOWN'));
UPDATE payments
SET provider_mode = CASE WHEN provider = 'DEMO' THEN 'DEMO' ELSE 'UNKNOWN' END
WHERE provider_mode IS NULL;
UPDATE checkout_payments
SET provider_mode = CASE WHEN demo THEN 'DEMO' ELSE 'UNKNOWN' END
WHERE provider_mode IS NULL;
ALTER TABLE customer_order_shares ADD CONSTRAINT ck_customer_share_provider_mode
    CHECK (provider_mode IS NULL OR provider_mode IN ('TEST', 'LIVE', 'DEMO', 'UNKNOWN'));
ALTER TABLE customer_order_provider_charges ADD CONSTRAINT ck_customer_provider_charge_provider_mode
    CHECK (provider_mode IS NULL OR provider_mode IN ('TEST', 'LIVE', 'DEMO', 'UNKNOWN'));
ALTER TABLE payment_allocations ADD CONSTRAINT ck_payment_allocation_provider_mode
    CHECK (provider_mode IS NULL OR provider_mode IN ('TEST', 'LIVE', 'DEMO', 'UNKNOWN'));
ALTER TABLE supplier_settlements ADD CONSTRAINT ck_supplier_settlement_provider_mode
    CHECK (provider_mode IS NULL OR provider_mode IN ('TEST', 'LIVE', 'DEMO', 'UNKNOWN'));
ALTER TABLE payment_allocations ADD CONSTRAINT ck_payment_allocation_fee_status
    CHECK (provider_fee_status IN ('NOT_REPORTED', 'PROVIDER_REPORTED'));
ALTER TABLE customer_order_provider_charges ADD CONSTRAINT ck_customer_provider_charge_source
    CHECK (calculation_source IN ('NOT_REPORTED', 'PROVIDER_REPORTED', 'LEGACY_UNAVAILABLE'));
