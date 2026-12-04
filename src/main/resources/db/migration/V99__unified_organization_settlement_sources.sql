ALTER TABLE supplier_settlements
    ALTER COLUMN payment_allocation_id DROP NOT NULL,
    ADD COLUMN customer_order_share_id UUID UNIQUE REFERENCES customer_order_shares(id);

ALTER TABLE supplier_settlements
    ADD CONSTRAINT ck_supplier_settlement_source
    CHECK ((payment_allocation_id IS NOT NULL AND customer_order_share_id IS NULL)
        OR (payment_allocation_id IS NULL AND customer_order_share_id IS NOT NULL));
