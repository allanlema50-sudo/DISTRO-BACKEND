ALTER TABLE payout_beneficiaries
    ALTER COLUMN provider_recipient_code DROP NOT NULL,
    ADD COLUMN encrypted_destination TEXT;

ALTER TABLE payout_beneficiaries DROP CONSTRAINT ck_payout_beneficiary_provider;
ALTER TABLE payout_beneficiaries ADD CONSTRAINT ck_payout_beneficiary_provider
    CHECK (provider IN ('PAYSTACK', 'DARAJA'));
ALTER TABLE payout_beneficiaries ADD CONSTRAINT ck_payout_beneficiary_destination
    CHECK (
        (provider = 'PAYSTACK' AND provider_recipient_code IS NOT NULL AND encrypted_destination IS NULL)
        OR
        (provider = 'DARAJA' AND method = 'MOBILE_MONEY'
            AND provider_recipient_code IS NULL AND encrypted_destination IS NOT NULL)
    );

DROP INDEX uk_payout_beneficiary_active_org_currency;
CREATE UNIQUE INDEX uk_payout_beneficiary_active_org_currency_provider_mode
    ON payout_beneficiaries(organization_id, currency, provider, provider_mode)
    WHERE status = 'ACTIVE';

ALTER TABLE settlement_batches DROP CONSTRAINT ck_settlement_batch_provider;
ALTER TABLE settlement_batches ADD CONSTRAINT ck_settlement_batch_provider
    CHECK (provider IN ('PAYSTACK', 'DARAJA'));
