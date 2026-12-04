# LogiFlow backend: end-to-end flows and code map

This guide explains the main journeys in plain language and links each one to the backend code that participates. It describes the current repository behavior, not a proposed redesign. Provider callbacks, scheduled jobs, and database records are backend-to-backend work; a browser redirect is never proof that money moved.

## How to view and edit these diagrams

The diagrams below are Mermaid source embedded in Markdown. The most convenient workflow for this repository is:

1. Open this file in VS Code and use a Mermaid/Markdown preview extension to preview while editing.
2. Push the Markdown to GitHub; GitHub renders Mermaid blocks in Markdown files, pull requests, and other supported views.
3. For a presentation image, paste one diagram at a time into the [Mermaid Live Editor](https://mermaid.live/) and export SVG or PNG. Keep this Markdown as the editable source so diagrams can be reviewed and versioned with the code.

GitHub documents native Mermaid rendering in Markdown, and Mermaid's editor supports pasting source and exporting diagram images. [GitHub diagram documentation](https://docs.github.com/en/get-started/writing-on-github/working-with-advanced-formatting/creating-diagrams) · [Mermaid getting started](https://mermaid.ai/open-source/intro/getting-started.html)

## 1. Big picture: how a request moves through the backend

Controllers expose HTTP APIs. Security resolves the caller from a JWT, services apply business rules and coordinate a transaction, repositories read/write PostgreSQL, and integrations contact payment/email providers. Scheduled jobs recover work that cannot safely depend on a user's browser staying open.

```mermaid
flowchart LR
    U[Customer / staff / admin / driver] --> UI[Web or mobile app]
    UI -->|HTTPS + access token| SEC[Security filter and role checks]
    SEC --> CTRL[REST controller]
    CTRL --> SVC[Business service]
    SVC --> REPO[Spring Data repositories]
    REPO --> DB[(PostgreSQL + Flyway schema)]
    SVC --> DOMAIN[Entities, enums, state machines, DTO mapping]
    SVC --> PSP[Paystack / Daraja / email integrations]
    PSP -->|webhook or callback| CTRL
    JOB[Scheduled recovery / reconciliation jobs] --> SVC
    JOB --> REPO
    SVC --> EVT[Application events]
    EVT --> LISTENER[After-commit listeners / fulfilment]
    LISTENER --> SVC
    SVC -->|JSON response| CTRL
    CTRL --> UI
```

Typical request path: `Controller -> Service -> Repository -> Entity/DTO`. Do not have a frontend call repositories or provider secrets. Never trust a payment status sent by the client.

## 2. Sign-up, verification, login, and organization onboarding

Individual account authentication and organization approval are related but separate. A user can verify/login, while an organization access request may still need platform-admin review and activation.

```mermaid
flowchart TD
    A[User submits registration] --> B[AuthController / AuthService validates fields]
    B --> C[Create account and issue verification OTP]
    C --> D[OtpService stores expiry and attempt limits]
    D --> E[OTP sender delivers code by configured provider]
    E --> F{User submits valid OTP?}
    F -- No / expired --> D
    F -- Yes --> G[Account verified]
    G --> H[Login: verify password and account state]
    H --> I[Issue short-lived access JWT + refresh token]
    I --> J[Protected API requests pass JwtAuthFilter]
    J --> K{Access token expired?}
    K -- No --> L[Controller receives AuthenticatedUser]
    K -- Yes --> M[Refresh endpoint rotates/validates refresh token]
    M --> I
    L --> N[Logout revokes refresh token]

    O[Organization applicant submits documents] --> P[AccessRequestController / AccessRequestService]
    P --> Q[Validate, limit, and securely store submission]
    Q --> R[Super Admin reviews request]
    R --> S{Approve?}
    S -- Reject --> T[Rejected status and audit trail]
    S -- Approve --> U[Activation email/token]
    U --> V[Applicant activates organization account]
    V --> B
```

**Main code:** `controller/AuthController.java`, `service/AuthService.java`, `service/OtpService.java`, `security/JwtAuthFilter.java`, `security/JwtAuthenticationService.java`, `service/AccessRequestService.java`, `controller/AccessRequestController.java`, `controller/admin/AdminAccessRequestController.java`, `service/InvitationService.java`, and `configuration/SecurityConfig.java`.

The organization invitation workflow is a separate route for adding team members to an existing organization: `OrganizationInvitationController` / `UserInvitationController` call `InvitationService`; accepting an invitation creates or attaches a user under the invitation's organization and role. Authorization and tenant checks still apply on later requests.

## 3. Product publication and discovery

Manufacturers create and maintain stock items; publication controls visibility. Distributors can discover manufacturers and products, while customer discovery can use distributor reseller listings. The catalog API is not itself an order or payment.

```mermaid
flowchart TD
    M[Manufacturer staff/admin] --> C[ProductController / StockService creates or updates item]
    C --> DB[(StockItem and inventory records)]
    C --> P[ProductLifecycleService publishes/unpublishes]
    P -->|published and eligible| D[Distributor searches catalog]
    D --> AUTH[ProductAuthorizationService checks access/offer rules]
    AUTH --> INV[Inventory and price response]
    INV --> PO[Distributor may create purchase order]
    P --> LIST[ResellerListingService manages distributor-facing listings]
    LIST --> CUSTOMER[Customer searches public reseller catalog]
    CUSTOMER --> ORDER[Customer may create order]
```

**Main code:** `controller/ProductController.java`, `service/StockService.java`, `service/ProductLifecycleService.java`, `controller/ProductCatalogController.java`, `service/ProductCatalogService.java`, `service/ProductAuthorizationService.java`, `controller/ResellerListingController.java`, `controller/CustomerResellerCatalogController.java`, and `service/ResellerListingService.java`.

## 4. Distributor buys from manufacturer: purchase order flow

The distributor creates a purchase order from manufacturer products. The manufacturer reviews it, then accepts/rejects and works through picking and packing. Payment can be a direct purchase-order Daraja STK Push, or a distributor's centralized marketplace checkout can pay for its cart through Daraja or Paystack's configured checkout channels. These are two entry paths; use the API path your frontend is integrating.

```mermaid
flowchart TD
    D[Distributor selects manufacturer products] --> PO[POST purchase order / PurchaseOrderService.create]
    PO --> RES[Validate ownership, product, price, and stock]
    RES --> HOLD[Reserve stock and create order lines]
    HOLD --> M[Manufacturer lists and reviews purchase order]
    M --> DEC{Accept?}
    DEC -- Reject --> REJ[Record decision; release reservation as applicable]
    DEC -- Accept --> PICK[Manufacturer picks order quantities]
    PICK --> PACK[Manufacturer packs order]
    PACK --> READY[Ready for dispatch]
    HOLD -. Direct PO payment path .-> PAY[PaymentController: orderType=PURCHASE_ORDER]
    PAY --> STK[Daraja STK Push to distributor phone]
    STK --> MP[Daraja callback to backend]
    MP --> VERIFY[Correlate callback IDs and query Daraja status]
    VERIFY -->|verified success| SETTLED[Mark PO payment settled]
    SETTLED --> READY
    HOLD -. Centralized cart path .-> CHECK[CheckoutController: create marketplace checkout]
    CHECK --> CP{Payment method}
    CP -->|Daraja| STK2[Daraja STK Push]
    CP -->|Paystack card / mobile money / other enabled channel| PS[Paystack hosted checkout]
    STK2 --> HOOK[Provider callback/webhook processed by backend]
    PS --> HOOK
    HOOK --> VERIFIED[Verify and correlate provider result]
    VERIFIED -->|success| ALLOC[Mark checkout paid; create allocations and ledger records]
    ALLOC --> SETTLED
```

**Payment detail:** The direct purchase-order endpoint is handled by `PaymentService` and Daraja. Centralized marketplace checkout is handled by `CentralizedCheckoutService`; Paystack methods are limited to the channels supported by the account and represented by the request. A Paystack browser return is not a confirmation. The backend webhook/reconciliation path is authoritative.

**Main code:** `controller/PurchaseOrderController.java`, `service/PurchaseOrderService.java`, `controller/ManufacturerPurchaseOrderController.java`, `service/PaymentService.java`, `controller/CheckoutController.java`, `service/CentralizedCheckoutService.java`, `service/PaystackPaymentService.java`, `service/ProviderWebhookInboxService.java`, and `service/FinancialLedgerService.java`.

## 5. Customer buys from distributor: order and payment methods

There are two customer payment providers in the current backend: Daraja STK Push and Paystack hosted checkout. For Paystack, the customer can complete the configured checkout channels (the card flow is explicitly supported; mobile-money options are generic Paystack channels and depend on the merchant account). The UI must show the method the backend actually requested and must not claim an M-Pesa rail unless that provider/rail is specifically selected and supported.

```mermaid
flowchart TD
    C[Customer browses distributor catalog] --> O[Create order / OrderService]
    O --> R[Reserve distributor stock; order PAYMENT_PENDING]
    R --> CHOOSE{Choose payment method}
    CHOOSE -->|Daraja M-Pesa| D1[PaymentService -> STK Push]
    CHOOSE -->|Paystack card| P1[CustomerOrderPaystackPaymentService -> initialize hosted payment]
    CHOOSE -->|Paystack mobile money or another enabled channel| P2[Paystack hosted checkout with selected generic channel]
    D1 --> D2[Customer approves prompt on phone]
    D2 --> D3[Daraja POSTs callback to backend]
    D3 --> D4[Check callback token + request IDs; query Daraja]
    D4 --> RESULT{Amount and provider status match?}
    P1 --> P3[Customer completes Paystack page]
    P2 --> P3
    P3 --> REDIRECT[Browser returns to frontend callback page]
    P3 --> P4[Paystack POSTs signed webhook to backend]
    P4 --> P5[Verify signature; persist inbox event; process asynchronously]
    P5 --> P6[Match reference, amount, currency, status]
    P6 --> RESULT
    P6 -. If webhook is delayed .-> RECON[Scheduled Paystack verification job]
    RECON --> RESULT
    RESULT -->|Verified success| PAID[Confirm payment and order; record balanced ledger capture]
    RESULT -->|Final failure| FAIL[Fail payment; release reserved stock]
    RESULT -->|Unknown / still processing| WAIT[Keep order/payment pending; reconcile before another charge]
    PAID --> FULFIL[Distributor picks, packs, dispatches, and delivers]
```

The frontend should show `PENDING / CHECKING` after returning from Paystack and ask the backend for status. It should not treat a query parameter or redirect as proof of payment. The backend validates payment status independently and retains unresolved attempts to prevent accidental double charging.

**Main code:** `controller/OrderController.java`, `service/OrderService.java`, `controller/PaymentController.java`, `service/PaymentService.java`, `service/CustomerOrderPaystackPaymentService.java`, `service/CustomerOrderPaymentAttemptStore.java`, `repository/CustomerPaymentAttemptRepository.java`, `service/PaystackCustomerOrderReconciliationJob.java` (scheduled verification), `service/FinancialLedgerService.java`, and `service/OrderReservationExpiryJob.java`.

## 6. Captured money, commission, delivery hold, and supplier payout

Collection and payout are separate operations. Both commercial payment routes now feed the same organization settlement and payout-attempt lifecycle, while retaining their own release condition and source identity:

- **Customer pays distributor:** verified Daraja or Paystack payment creates provider/mode-stamped goods and delivery shares. The distributor's goods share (and an assigned organization driver's delivery share) becomes payable only after delivery, the configured inspection window, and no open customer issue. Each released organization share creates one `SupplierSettlement` linked to that `CustomerOrderShare`.
- **Distributor pays manufacturer:** a verified centralized checkout creates payment allocations and supplier settlements. An allocation becomes payout-eligible only after shipment receipt and the configured post-receipt hold.

Both sources use organization beneficiaries, settlement batches, durable payout attempts, callback/webhook reconciliation, and payout/reversal journals. `sourceType`/`sourceId` on settlement responses distinguish `CUSTOMER_ORDER_SHARE` from `PURCHASE_ORDER_ALLOCATION`. The legacy `POST /api/v1/admin/organization-payouts` endpoint still records a payout performed outside this provider lifecycle; it is not the automated payout path.

```mermaid
flowchart TD
    CAP[Provider payment verified] --> SPLIT{Payment route}
    SPLIT -->|Customer to distributor| SHARE[Create provider/mode-stamped goods and delivery shares]
    SHARE --> DELIVERY[Order delivered; inspection window passes; no open issue]
    DELIVERY --> CLEARED[Post share-clear ledger journal and create settlement per organization share]
    SPLIT -->|Distributor to manufacturer| LEDGER[Post checkout allocation ledger journal]
    LEDGER --> POSETTLE[Create allocation-backed pending settlement]
    POSETTLE --> RECEIPT[Distributor confirms shipment receipt]
    RECEIPT --> HOLD{Post-receipt hold elapsed?}
    HOLD -- No --> WAIT[Remain pending; no payout yet]
    HOLD -- Yes --> BENEF[Organization has active payout beneficiary?]
    CLEARED --> BENEF
    BENEF -- No --> ONBOARD[Organization resolves bank name or enters mobile-money destination]
    ONBOARD --> RECIP[Backend creates provider-specific destination; review policy applies]
    RECIP --> BENEF
    BENEF -- Yes --> MODE{Payout workflow}
    MODE -->|Paystack TEST automation and eligible TEST collection| AUTO[Job creates/executes audited TEST batch]
    MODE -->|Manual workflow| ADMIN[Super Admin creates, approves, executes batch]
    AUTO --> ROUTE[Use payout provider matching collection provider and mode]
    ADMIN --> ROUTE
    ROUTE -->|PAYSTACK| TRANSFER[Paystack transfer with stable reference]
    ROUTE -->|DARAJA| B2C[Daraja B2C request to saved Safaricom number]
    TRANSFER --> STATUS{Provider result}
    B2C --> STATUS
    STATUS -->|Confirmed success| SETTLED[Settlement SETTLED; payout attempt recorded]
    STATUS -->|Definite failure| FAIL[Settlement FAILED; admin may retry safely]
    STATUS -->|Paystack unknown| RECON[Keep unresolved; verify the same transfer reference]
    STATUS -->|Daraja unknown or callback missing| SAFE[Keep OUTCOME_UNKNOWN; block retries]
    RECON --> STATUS
    SETTLED --> POUT[Post payout journal once]
    STATUS -->|Later reversal| REV[Mark reversed and post reversal journal]
```

For Daraja B2C, the Super Admin settlement screen can filter by provider and
status. A conclusive B2C failure appears under `status=FAILED&provider=DARAJA`;
the admin reviews its attempt history and may explicitly retry, which starts a
new attempt with a new reference. A timeout or missing result appears as
`PROCESSING` settlement plus an `OUTCOME_UNKNOWN` attempt and cannot be retried.
The admin checks Safaricom evidence and uses the audited
`POST /api/v1/admin/financial/settlements/{settlementId}/attempts/{attemptId}/resolve-daraja`
action. Confirmed paid posts the payout journal; confirmed not paid moves the
settlement to `FAILED`, after which an explicit retry is allowed. This is
operator-led evidence reconciliation, not an automatic Daraja status poll.

`SUPPLIER_SETTLEMENT_DELIVERY_HOLD_DAYS=0` removes only the extra wait after manufacturer shipment receipt. Customer-order shares still wait for delivery and the customer inspection window. It does **not** bypass payment verification, beneficiary activation, eligibility rules, or the provider payout. Paystack TEST automation can process eligible TEST-funded customer-order shares and marketplace allocations, but a Paystack TEST success is not a real transfer. Daraja B2C is manually batched; a missing callback remains unresolved until an administrator checks evidence and records an audited resolution. Never resend an ambiguous Daraja payout.

### Daraja B2C result, failure, and missing-callback handling

```mermaid
sequenceDiagram
    actor Admin as Super Admin
    participant API as LogiFlow API
    participant DB as Payment database
    participant Daraja as Daraja B2C
    participant Evidence as Safaricom portal/statement evidence

    API->>DB: Commit payout attempt + unique reference (PROCESSING)
    API->>Daraja: Submit B2C payout with that attempt reference
    alt Daraja result callback confirms paid
        Daraja-->>API: ResultCode = 0 + receipt
        API->>DB: Mark attempt/settlement SUCCEEDED/SETTLED; post payout journal once
    else Daraja result callback confirms failure
        Daraja-->>API: Non-zero ResultCode
        API->>DB: Mark attempt/settlement FAILED; retain provider reason
        Admin->>API: GET settlements?status=FAILED&provider=DARAJA
        Admin->>API: GET settlement/{id}/attempts
        Admin->>API: POST settlement/{id}/retry after review
        API->>DB: Create a new attempt with a new reference
        API->>Daraja: Submit the explicit retry
    else Timeout or result callback missing
        Daraja-->>API: Timeout callback, or no conclusive callback
        API->>DB: Keep attempt OUTCOME_UNKNOWN; do not retry
        Admin->>API: GET settlements?status=PROCESSING&provider=DARAJA
        Admin->>API: GET settlement/{id}/attempts
        Admin->>Evidence: Verify whether funds moved
        alt Evidence confirms payout occurred
            Admin->>API: POST .../attempts/{attemptId}/resolve-daraja (CONFIRMED_PAID)
            API->>DB: Mark settled and post payout journal once
        else Evidence confirms no payout
            Admin->>API: POST .../resolve-daraja (CONFIRMED_NOT_PAID + attestation)
            API->>DB: Mark failed; preserve audit evidence
            Admin->>API: Explicitly retry only after reviewing the resolved failure
            API->>DB: Create a fresh attempt/reference before dispatch
        end
    end
```

The Admin settlement list accepts both `status` and `provider` filters. Failed
B2C payouts are therefore directly filterable, and the attempt-history endpoint
shows each provider reference, result, and failure reason. `FAILED` is
actionable: an authorized Super Admin can retry or, when appropriate, reassign
an eligible beneficiary. `OUTCOME_UNKNOWN` is not a failure: it can only be
resolved with Safaricom evidence using the audited manual-resolution endpoint.
No automatic query/polling or automatic resend is currently implemented for
Daraja B2C.

**Main code:** `controller/PayoutBeneficiaryController.java`, `service/PaystackSettlementService.java`, `service/OrganizationPayoutService.java`, `service/PaystackTestAutomaticSettlementJob.java`, `service/PaystackSettlementDispatchStore.java`, `service/PaystackSettlementReconciliationJob.java`, `service/FinancialLedgerService.java`, `service/CommissionRuleService.java`, `service/ProviderWebhookInboxService.java`, and `controller/admin/AdminFinancialController.java`.

## 7. Distribution and customer delivery logistics

The backend tracks the commercial order separately from the trip/vehicle/driver activity. Warehouse preparation happens before dispatch. The trip/stop workflow records assignment, movement, location updates, and delivery proof. A confirmed receipt can publish an after-commit event consumed by payment/settlement eligibility logic.

```mermaid
flowchart TD
    READY[Paid or approved order ready to fulfil] --> PICK[Warehouse staff record picked quantities]
    PICK --> PACK[Record packing; validate complete quantities]
    PACK --> DISPATCHABLE{Ready to dispatch?}
    DISPATCHABLE -- No --> PACK
    DISPATCHABLE -- Yes --> SHIP[Create shipment or manufacturer shipment group]
    SHIP --> TRIP[Create trip; attach shipment/group and stops]
    TRIP --> ASSIGN[Assign rider/driver and vehicle]
    ASSIGN --> START[Dispatch trip; state machine validates transition]
    START --> TRACK[Driver sends periodic GPS/location pings]
    TRACK --> STOP[Driver updates stop status]
    STOP --> PROOF{Delivery proof required?}
    PROOF -->|Customer OTP| OTP[Issue OTP to customer; driver submits code]
    PROOF -->|Receipt/status evidence| EVID[Record receipt evidence]
    OTP --> DELIVERED[Mark stop/order delivered]
    EVID --> DELIVERED
    DELIVERED --> EVENT[Publish after-commit delivery event]
    EVENT --> HOLD[Payment/settlement becomes eligible after configured hold]
    TRIP --> EXCEPTION[Failed delivery, cancellation, or trip exception]
    EXCEPTION --> RECOVER[Authorized reassignment or status recovery]
```

Manufacturer outbound shipments can combine shipment groups and stops; customer-order deliveries use the customer order/trip preparation path. They share trip/driver/vehicle infrastructure but have different source records and authorization rules.

**Main code:** `controller/OrderController.java`, `service/OrderService.java`, `controller/ShipmentController.java`, `service/ShipmentService.java`, `controller/TripController.java`, `service/TripService.java`, `service/DispatchService.java`, `statemachine/TripStateMachine.java`, `statemachine/OrderStateMachine.java`, `security/TripAccessService.java`, `controller/VehicleController.java`, `service/VehicleService.java`, `controller/DriverController.java`, and `service/DriverService.java`.

## 8. Stock control and audit

Stock changes are organization-scoped and should be traceable. Normal edits, warehouse assignments, order reservations, picking/packing, and formal stock audits are separate operations. An audit compares counted quantity to recorded quantity and requires an authorized adjustment decision rather than silently rewriting history.

```mermaid
flowchart TD
    STOCK[Stock item + warehouse inventory] --> CHANGE{Reason for change}
    CHANGE -->|Catalog edit| PRODUCT[StockService/ProductLifecycleService validates item ownership]
    CHANGE -->|Order created| RESERVE[Reserve quantity for order]
    CHANGE -->|Order picked/packed| FULFIL[Record pick and pack movements]
    CHANGE -->|Physical count| AUDIT[StockAuditService creates audit]
    AUDIT --> COUNT[Staff submits counted quantities]
    COUNT --> COMPARE[Compare expected vs counted]
    COMPARE --> DECIDE{Adjustment allowed and approved?}
    DECIDE -- No --> OPEN[Keep audit open / request correction]
    DECIDE -- Yes --> LOCK[Lock and refresh current stock]
    LOCK --> APPLY[Apply adjustment and persist stock ledger/audit history]
```

**Main code:** `controller/StockController.java`, `service/StockService.java`, `controller/StockAuditController.java`, `service/StockAuditService.java`, `service/StockAuditRequestService.java`, `service/StockLocationService.java`, and corresponding repositories/entities in `repository/` and `Domain/entity/`.

## 9. Super Admin finance, operational reports, and reconciliation

The platform has several kinds of reports. Operational reports aggregate LogiFlow orders, payments, deliveries, and inventory. The financial reconciliation report compares related records stored locally. Provider transaction matching queries Paystack and compares a page of provider transactions to local records; it is not a bank statement reconciliation unless bank/provider statements are imported and matched separately.

```mermaid
flowchart LR
    ADMIN[Super Admin UI] --> READ[AdminPaymentController / AdminFinancialController]
    READ --> ACTIVITY[Unified payment activity and filters]
    READ --> LEDGER[Journal and account queries]
    READ --> SETTLE[Beneficiaries, batches, settlements, attempts]
    READ --> REFUND[Refund and dispute review]
    READ --> WEBHOOK[Webhook inbox and dead-letter retry]
    READ --> REPORT[FinancialReconciliationReportService]
    REPORT --> LOCAL[(Payments, allocations, refunds, disputes, settlements, journals)]
    READ --> MATCH[PaystackTransactionMatchingService]
    MATCH --> PSP[Paystack transaction API]
    MATCH --> LOCAL
    ADMIN --> OPS[ReportController / ReportService]
    OPS --> DATA[(Orders, payment records, delivery, inventory, organizations)]
    READ --> AUDIT[AuditLogController / AuditLogService]
    AUDIT --> HISTORY[(Who changed what and when)]
```

**Main code:** `controller/admin/AdminPaymentController.java`, `service/AdminPaymentActivityService.java`, `controller/admin/AdminFinancialController.java`, `service/FinancialReconciliationReportService.java`, `service/PaystackTransactionMatchingService.java`, `service/FinancialLedgerService.java`, `service/ReportService.java`, `service/AdminDashboardService.java`, and `service/AuditLogService.java`.

## 10. Notifications and support services

OTP and email are delivered through configured providers. User push-token APIs store device tokens, but token registration alone does not mean the backend currently delivers push notifications through FCM/APNs. WebSocket notifications are a separate in-app channel.

```mermaid
flowchart TD
    SVC[Auth / order / logistics / admin service] --> EVT[Domain event or direct notification request]
    EVT --> MAIL[EmailProviderClient: Brevo or Mailgun]
    EVT --> OTP[OtpSender: configured OTP provider]
    EVT --> DB[(Notification records / preferences)]
    DB --> API[NotificationController / organization notification APIs]
    API --> WEB[Web/mobile fetch or acknowledge notifications]
    EVT --> WS[WebSocket/STOMP broker when emitted]
    WS --> APP[Connected client]
    DEVICE[Push-token registration API] --> TOKENS[(Stored device tokens)]
    TOKENS -. Delivery provider integration is separate .-> TODO[FCM/APNs delivery not implied by token storage]
```

**Main code:** `service/NotificationService.java`, `service/OrganizationNotificationService.java`, `service/OrganizationNotificationPreferencesService.java`, `service/EmailOtpSender.java`, `configuration/EmailProviderConfiguration.java`, `integration/notification/`, `configuration/WebSocketConfig.java`, and `security/StompChannelInterceptor.java`.

## 11. Code map: where to start when tracing a feature

| Layer | Responsibility | Examples |
| --- | --- | --- |
| `controller/` | HTTP route, request/response binding, role annotations | `AuthController`, `OrderController`, `CheckoutController`, `TripController` |
| `controller/admin/` | Platform-wide Super Admin APIs | `AdminFinancialController`, `AdminPaymentController`, `AdminReportController` |
| `service/` | Rules, transactions, orchestration, provider workflows | `OrderService`, `PaymentService`, `CentralizedCheckoutService`, `TripService` |
| `repository/` | Database reads/writes and locking queries | `PaymentRepository`, `CheckoutRepository`, `TripRepository` |
| `Domain/entity/` | Persistent records and relationships | `Payment`, `Checkout`, `SupplierSettlement`, `Trip` |
| `Domain/enums/` + `statemachine/` | Allowed business states and transitions | `PaymentStatus`, `TripStatus`, `OrderStateMachine` |
| `dto/` | Validated API request/response shapes | `PaymentInitiateRequest`, `CheckoutResponse`, `TripResponse` |
| `security/` + `configuration/` | Authentication, tenant/role checks, CORS, provider wiring | `JwtAuthFilter`, `TenantAccessGuard`, `SecurityConfig` |
| `integration/` | Provider-specific HTTP clients | Paystack service, Daraja provider, email clients |
| `event/` + scheduled jobs | After-commit work, retries, reconciliation, expiry | `PurchaseOrderPaymentVerifiedEvent`, webhook/reconciliation jobs |
| `resources/db/migration/` | Versioned PostgreSQL schema evolution | Flyway `V*.sql` files |

### Reading a feature from API to database

1. Find the route in the controller and note its role/permission annotations.
2. Follow the controller call into the service; this is where the business decision should live.
3. Follow repository calls to see what is locked, saved, or queried.
4. Check entity relationships and enums/state machine for persistent state changes.
5. For provider flows, inspect both the outbound adapter and callback/webhook/reconciliation path.
6. Check migrations and tests for new state, constraints, retries, and idempotency.

## 12. Suggested presentation order

For a non-technical walkthrough, present the diagrams in this order: (1) big picture, (2) account and organization onboarding, (3) product discovery and purchase order, (4) customer order and payment, (5) delivery logistics, (6) supplier payout and ledger, then (7) Super Admin reporting. This follows a real user journey: join, find goods, place an order, pay, move goods, settle accounts, and review the activity.
