# Phase 1 report

Live Part A was attempted on 1 Dec 2026 against the deployed Render service. No push, no merge, no migration, no environment change, and no direct database write.

## Deployed version

Render service `srv-dbcb6tnavr4c73a5sg3g`, deploy `dep-dc6kldtbedkc73ft8460`, status live. Commit `7e9931227b7a3e5efaa237fdbc1ff107bb19bd5b` (merge of pull request 126). This reconciliation branch starts from that commit and is not deployed.

The user confirmed the payment keys on Render are sandbox and test. The key values were not read. `MPESA_BASE_URL` was not changed.

## Part A — live single-distributor flow

No test-login environment variables were set in this process. Names checked included anything containing TEST, DISTRO, LOGIFLOW, ADMIN, LOGIN, or PASSWORD, in the process, user, and machine environments. `DISTRO-BACKEND\.env` is absent. A `SUPABASE_SERVICE_ROLE_KEY` is present and was not used, because this run is API-only.

No request was sent. No order, payment, ledger row, trip, driver, or vehicle was created. Real accounts were not used.

| Step | Result | Endpoint |
| --- | --- | --- |
| Customer order | BLOCKED | `POST /api/v1/orders` was not called. No test customer or TEST- distributor login was available. |
| Sandbox payment | BLOCKED | `POST /api/v1/payments/initiate` was not called. This is not a payment failure. |
| Callback | BLOCKED | `POST /api/v1/payments/mpesa/callback` was not called. |
| Ledger credit | BLOCKED | No capture was posted. The deployed code still credits the full amount to the distributor. |
| Pack | BLOCKED | Not reached. |
| Create trip | BLOCKED | Not reached. `POST /api/v1/trips`. |
| Assign driver and vehicle | BLOCKED | Not reached. `PATCH /api/v1/trips/{id}/assign`. |
| Dispatch | BLOCKED | Not reached. `POST /api/v1/trips/{id}/dispatch`. |
| Location post | BLOCKED | Not reached. `POST /api/v1/trips/{id}/location`. |
| Tracking read | BLOCKED | Not reached. `GET /api/v1/trips/{id}/tracking`. |
| Delivery OTP | BLOCKED | Not reached. No OTP was read or stored. |
| DELIVERED | BLOCKED | `POST /api/v1/trips/{tripId}/stops/{stopId}/confirm` was not called. |

Records created: none.

To run this on the live API, set test logins in the environment and say to continue. Suggested names, values not stored here: `TEST_SUPER_ADMIN_EMAIL`, `TEST_SUPER_ADMIN_PASSWORD`, `TEST_CUSTOMER_EMAIL`, `TEST_CUSTOMER_PASSWORD`, `TEST_CUSTOMER_PHONE`.

## Reconciliation

Built on local branch `feature/customer-order-reconciliation`. Not pushed, not migrated, not deployed. The flag is off by default, so deployed and local behavior stays the full distributor credit until `CUSTOMER_ORDER_RECONCILIATION_ENABLED=true`.

When the flag is on, a verified customer payment whose amount matches goods plus delivery posts the full amount to `PLATFORM_CLEARING`, takes a goods fee (default 3 percent, half-up, saved on the order), and leaves the distributor goods share `PENDING`. The delivery share stays unallocated until dispatch, then follows the driver's organization. A driver with no organization is MyDistro. Shares clear 24 hours after `delivered_at` if no open issue. `POST /api/v1/orders/{orderId}/issues` holds the order. Pack and dispatch refuse a failed reconciliation or a hold. A repeated capture does not post twice. Provider charge rows are stored with a null amount and payer `UNDECIDED`. Payout still uses only `ORGANIZATION_PAYABLE`, so pending and held shares cannot be paid out. Wholesale commission is unchanged. Old orders with no reconciliation status keep the old path.

Worked example, own driver: goods 8000, delivery 500, fee 240, distributor 8260, MyDistro 240. Paid 8500.

### Environment variables

| Name | Default |
| --- | --- |
| `CUSTOMER_ORDER_RECONCILIATION_ENABLED` | `false` |
| `CUSTOMER_ORDER_PLATFORM_FEE_PERCENT` | `3.00` |
| `CUSTOMER_ORDER_INSPECTION_HOURS` | `24` |
| `CUSTOMER_ORDER_SHARE_CLEAR_MS` | `60000` |

### Tests

```
.\mvnw.cmd "-Dtest=CustomerOrderReconciliationServiceTest,OrganizationPayoutPendingShareTest" -DfailIfNoTests=false test
```

Result: Tests run: 5, Failures: 0. Finished 2026-12-01T11:45:32+03:00. JDK 21. No migration was applied.

### Rollback

Leave the flag false. Do not deploy this branch. The migration `V96__customer_order_reconciliation.sql` is additive. If it is later applied and the code is reverted, the new tables and columns can stay unused. Do not drop them.
