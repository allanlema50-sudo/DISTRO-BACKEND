# Organization payout beneficiary onboarding

These APIs are for manufacturer and distributor administrators. Paystack keys stay
on the backend; clients must not call Paystack directly.

## Destination options

Load the current Paystack-supported KES destinations when opening the payout
destination form:

```http
GET /api/v1/finance/beneficiaries/banks?currency=KES
GET /api/v1/finance/beneficiaries/mobile-money-providers?currency=KES&provider=PAYSTACK
GET /api/v1/finance/beneficiaries/mobile-money-providers?currency=KES&provider=DARAJA
Authorization: Bearer <organization-admin-token>
```

The bank list is Paystack-only and is for bank-account destinations. The
mobile-money endpoint is provider-specific: `provider=PAYSTACK` returns the
mobile-money channels Paystack makes available to the account, while
`provider=DARAJA` returns the Safaricom M-Pesa destination when B2C is enabled.
Use the returned `code` as `bankCode` for Paystack. Do not show the generic
Paystack mobile-money channel as a verified M-Pesa-only destination.

Each option contains `name`, `code`, `currency`, `type`, and `active`.

## Verify a bank account

After the user selects a bank and enters an account number, resolve it through
the backend:

```http
POST /api/v1/finance/beneficiaries/resolve-bank-account
Content-Type: application/json
Authorization: Bearer <organization-admin-token>

{
  "accountNumber": "0123456789",
  "bankCode": "68",
  "currency": "KES"
}
```

The response contains Paystack's `accountName`, selected `bankCode` and
`bankName`, `currency`, and a masked account number. Show the returned name as
read-only and require the user to confirm that it is correct before continuing.
The backend resolves the account again during beneficiary creation and rejects
the request if the submitted confirmed name no longer matches.
This verifies the name Paystack associates with that bank account; it does not
prove that the organization is the legal owner or replace business KYC.

## Create a beneficiary

```http
POST /api/v1/finance/beneficiaries
PUT  /api/v1/finance/beneficiaries/{beneficiaryId}
DELETE /api/v1/finance/beneficiaries/{beneficiaryId}
Content-Type: application/json
Authorization: Bearer <organization-admin-token>

{
  "provider": "PAYSTACK",
  "method": "BANK_ACCOUNT",
  "accountName": "Jane Doe",
  "currency": "KES",
  "accountNumber": "0123456789",
  "bankCode": "68",
  "detailsConfirmed": true
}
```

For mobile money, select a provider from the mobile-money options list and send
its code, the Kenyan phone number, and a user-entered recipient name:

```json
{
  "provider": "PAYSTACK",
  "method": "MOBILE_MONEY",
  "accountName": "Jane Doe",
  "currency": "KES",
  "mobileNumber": "+254700000001",
  "bankCode": "MPESA",
  "detailsConfirmed": true
}
```

Paystack does not return a resolved account-holder name for its Kenyan mobile
money recipient example. Therefore the UI must ask the user to confirm the
phone number and recipient name, but must not label the name as provider-
verified.

For a Daraja B2C destination, the request is instead:

```json
{
  "provider": "DARAJA",
  "method": "MOBILE_MONEY",
  "accountName": "Jane Doe",
  "currency": "KES",
  "mobileNumber": "+254700000001",
  "detailsConfirmed": true
}
```

The backend encrypts the number at rest and returns only its mask. Daraja B2C
does not provide the bank-account-name resolution flow. A Daraja destination is
bound to the configured Daraja mode (`TEST` or `LIVE`); it cannot receive a
payout collected through another provider or environment.

The response status is `ACTIVE` when Super Admin review is disabled and Paystack
accepts the destination. When review is enabled it is `PENDING_REVIEW`; show that
state and explain that payout is unavailable until approval. Existing
beneficiaries are not automatically re-reviewed when the setting changes.

Organization admins can replace their own destination using `PUT` with the
same verified request body as creation. The backend creates a replacement
provider destination and suspends the previous record for history. Replacement
or removal is rejected while an unsettled payout references the old
destination. `DELETE` suspends it; historical settlements are never erased.
Draft products can be prepared without payout details, but publishing or
activating offers requires an active destination on an enabled rail. A paid
checkout additionally requires a destination matching the selected collection
provider and TEST/LIVE mode.

Configure:

```dotenv
PAYSTACK_BENEFICIARY_REVIEW_REQUIRED=false
```

Set to `true` to require the existing Super Admin beneficiary review action.
The setting defaults to `false`. `PAYSTACK_TRANSFERS_ENABLED` must also be true
for the destination-list, verification, and recipient-creation calls.

## Daraja B2C sandbox setup

The Daraja portal's **M-Pesa Sandbox** product described as B2B, B2C and C2B
includes the B2C payout API. Enable `MPESA_B2C_ENABLED=true` only after the
Daraja sandbox app has its B2C initiator, B2C shortcode, encrypted
`SecurityCredential`, and OAuth consumer credentials. The STK Push passkey is
not the B2C `SecurityCredential`. Use the backend callback URLs below; they are
not browser return URLs:

```text
POST https://distro-backend-09e7.onrender.com/api/v1/finance/settlements/daraja/b2c/result
POST https://distro-backend-09e7.onrender.com/api/v1/finance/settlements/daraja/b2c/timeout
```

Both callbacks receive a backend-added `?token=...` guard from
`MPESA_CALLBACK_SECRET`. Keep the token and all Daraja credentials in Render
secrets. Configure `PAYMENT_DESTINATION_ENCRYPTION_KEY` as a stable Base64
encoding of 32 random bytes; changing it later makes existing encrypted phone
destinations unreadable. Sandbox results must be displayed as `TEST`, never as
real funds delivered. Select Safaricom's separate **Transaction Status Sandbox**
product too if it is offered for the app; it is the proper provider-side route
for operational status checks when callbacks are delayed or lost.
