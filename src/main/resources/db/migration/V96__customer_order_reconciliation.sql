ALTER TABLE ledger_accounts DROP CONSTRAINT ck_ledger_account_type;
ALTER TABLE ledger_accounts ADD CONSTRAINT ck_ledger_account_type CHECK (
    account_type IN (
        'PROVIDER_CLEARING',
        'ORGANIZATION_PAYABLE',
        'PLATFORM_REVENUE',
        'PAYMENT_PROCESSING_PAYABLE',
        'PAYOUT_CLEARING',
        'PLATFORM_FEE_RECEIVABLE',
        'PLATFORM_CLEARING'
    )
);

ALTER TABLE orders ADD COLUMN reconciliation_status VARCHAR(20);
ALTER TABLE orders ADD COLUMN platform_fee_rate_percent NUMERIC(6, 3);
ALTER TABLE orders ADD COLUMN platform_fee_amount NUMERIC(19, 2);
ALTER TABLE orders ADD CONSTRAINT ck_orders_reconciliation_status
    CHECK (reconciliation_status IS NULL OR reconciliation_status IN ('RECONCILED', 'FAILED'));

CREATE TABLE customer_order_shares (
    id UUID PRIMARY KEY,
    order_id UUID NOT NULL REFERENCES orders(id),
    organization_id UUID REFERENCES organizations(id),
    share_type VARCHAR(20) NOT NULL,
    status VARCHAR(20) NOT NULL,
    amount NUMERIC(19, 2) NOT NULL,
    fee_rate_percent NUMERIC(6, 3),
    currency VARCHAR(3) NOT NULL,
    platform_delivery BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT ck_customer_order_share_type CHECK (share_type IN ('GOODS', 'DELIVERY')),
    CONSTRAINT ck_customer_order_share_status CHECK (status IN ('PENDING', 'HELD', 'CLEARED', 'REFUNDED')),
    CONSTRAINT uq_customer_order_share_type UNIQUE (order_id, share_type)
);

CREATE INDEX idx_customer_order_shares_status ON customer_order_shares(status);
CREATE INDEX idx_customer_order_shares_organization ON customer_order_shares(organization_id);

CREATE TABLE customer_delivery_issues (
    id UUID PRIMARY KEY,
    order_id UUID NOT NULL REFERENCES orders(id),
    reported_by UUID NOT NULL REFERENCES users(id),
    reason VARCHAR(40) NOT NULL,
    note VARCHAR(500),
    status VARCHAR(20) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT ck_customer_delivery_issue_status CHECK (status IN ('OPEN', 'RELEASED'))
);

CREATE INDEX idx_customer_delivery_issues_order ON customer_delivery_issues(order_id, status);

CREATE TABLE customer_order_provider_charges (
    id UUID PRIMARY KEY,
    order_id UUID NOT NULL REFERENCES orders(id),
    payment_id UUID NOT NULL UNIQUE REFERENCES payments(id),
    currency VARCHAR(3) NOT NULL,
    amount NUMERIC(19, 2),
    payer VARCHAR(20) NOT NULL DEFAULT 'UNDECIDED',
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);
