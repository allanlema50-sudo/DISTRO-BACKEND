# Phase 1 report

Live Part A was attempted on 1 Dec 2026 against the deployed Render service. No push, no merge, no migration, no environment change, and no direct database write.

## Deployed version

Render service `srv-dbcb6tnavr4c73a5sg3g`, deploy `dep-dc6kldtbedkc73ft8460`, status live. Commit `7e9931227b7a3e5efaa237fdbc1ff107bb19bd5b` (merge of pull request 126). This reconciliation branch starts from that commit and is not deployed.

The user confirmed the payment keys on Render are sandbox and test. The key values were not read. `MPESA_BASE_URL` was not changed.

## Part A — live run, 1 Dec 2026, second attempt

The test logins were present in the user environment. They were used and are not written here. No database connection was used. No payment was initiated.

| Step | Result | Endpoint and response |
| --- | --- | --- |
| Super admin sign-in | PASS | `POST /api/auth/login` returned 200. |
| Customer sign-in | PASS | `POST /api/auth/login` returned 200. |
| TEST distributor | PASS | `POST /api/organizations` returned 201. Id `a40ea539-8cdd-482b-9b03-c4a4a71e5581`, name `TEST-Distributor Part A`. |
| Distributor stock | FAIL | `POST /api/admin/stock` returned 400 `BAD_REQUEST`: platform stock creation supports manufacturer source inventory only. |
| TEST vehicle | PASS | `POST /api/v1/vehicles` returned 201. Id `99afb003-ca41-4890-8770-478bcb410471`, plate `TEST PARTA 1`, organization is the TEST distributor, status `ACTIVE`. |
| TEST manufacturer | PASS | `POST /api/organizations` returned 201. Id `3079acf5-f526-4e79-b7ef-7c3bef87b1d3`, name `TEST-Manufacturer Part A`. |
| TEST product | PASS | `POST /api/admin/stock` returned 201. Id `00277075-0376-4058-827c-32073eb9c208`, sku `TEST-PARTA-MFG`, name `TEST-Product Part A`, price 5, quantity 5. It belongs to the manufacturer. |
| Customer order | FAIL | `POST /api/v1/orders` returned 403 `ACCESS_DENIED`: stock item does not belong to the selected organization. A customer order requires a distributor offer. Creating an offer requires a distributor administrator. An invitation token is emailed and is not returned by the API, and no distributor login was provided. |
| Sandbox payment | BLOCKED | `POST /api/v1/payments/initiate` was not called. This is not a payment, callback, or ledger failure. |
| Callback | BLOCKED | Not called. |
| Ledger credit | BLOCKED | Not called. |
| Pack | BLOCKED | Not reached. Pack is limited to distributor staff. |
| Create trip | BLOCKED | Not reached. `POST /api/v1/trips` requires an organization identity, which the super admin token does not have. |
| Assign driver and vehicle | BLOCKED | Not reached. No spare phone was available, so no TEST driver was created. The customer phone was not reused. |
| Dispatch | BLOCKED | Not reached. |
| Location post | BLOCKED | Not reached. |
| Tracking read | BLOCKED | Not reached. |
| Delivery OTP | BLOCKED | Not reached. No OTP was read. |
| DELIVERED | BLOCKED | Not reached. |

Records created, and not deleted:

- Organization `a40ea539-8cdd-482b-9b03-c4a4a71e5581`, `TEST-Distributor Part A`
- Vehicle `99afb003-ca41-4890-8770-478bcb410471`, `TEST PARTA 1`
- Organization `3079acf5-f526-4e79-b7ef-7c3bef87b1d3`, `TEST-Manufacturer Part A`
- Stock item `00277075-0376-4058-827c-32073eb9c208`, `TEST-Product Part A`

No order, payment, ledger row, trip, or driver was created.

## Reconciliation

Built on local branch `feature/customer-order-reconciliation`. Not pushed, not migrated, not deployed. The flag is off by default, so deployed and local behavior stays the full distributor credit until `CUSTOMER_ORDER_RECONCILIATION_ENABLED=true`.

When the flag is on, a verified customer payment whose amount matches goods plus delivery posts the full amount to `PLATFORM_CLEARING`, takes a goods fee (default 3 percent, half-up, saved on the order), and leaves the distributor goods share `PENDING`. The delivery share stays unallocated until dispatch. It is credited to MyDistro only when the driver is reloaded and is an active, approved driver with no organization. Any other missing organization stops allocation and does not clear the delivery fee. A distributor-created driver is saved with that distributor's organization. Shares clear 24 hours after `delivered_at` if no open issue. `POST /api/v1/orders/{orderId}/issues` holds the order. Super admin `POST /api/v1/admin/customer-order-reconciliation/{orderId}/release` returns a hold to pending. `POST /api/v1/admin/customer-order-reconciliation/{orderId}/refund` marks shares refunded and does not credit the distributor. `GET /api/v1/admin/customer-order-reconciliation` returns the fee rate, platform fees, pending balances, cleared balances, cleared MyDistro delivery, and failed and held order ids. Pack and dispatch refuse a failed reconciliation or a hold. A repeated capture does not post twice. Provider charge rows are stored with a null amount and payer `UNDECIDED`. Payout still uses only `ORGANIZATION_PAYABLE`. Wholesale commission is unchanged. Old orders with no reconciliation status keep the old path. This is not deployed.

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

Result: Tests run: 7, Failures: 0. Finished 2026-12-01T11:58:40+03:00. JDK 21. No migration was applied.

Covered by `CustomerOrderReconciliationServiceTest`:

- Duplicate capture: `verifiedPaymentHoldsTheMoneyAndDoesNotCreditTheDistributorYet` calls the verified-payment method twice and expects one hold.
- Hold: `heldOrderDoesNotClear`.
- Before and after 24 hours: `clearingWaitsUntil24HoursAfterDelivery`.
- Missing driver organization: `missingDriverOrganizationIsNotTreatedAsMyDistro`.
- Release and refund: `superAdminCanReleaseOrRefundAHoldWithoutCreditingTheDistributor`.

`OrganizationPayoutPendingShareTest` checks that a zero cleared payable balance cannot be paid out.

### Rollback

Leave the flag false. Do not deploy this branch. The migration `V96__customer_order_reconciliation.sql` is additive. If it is later applied and the code is reverted, the new tables and columns can stay unused. Do not drop them.
