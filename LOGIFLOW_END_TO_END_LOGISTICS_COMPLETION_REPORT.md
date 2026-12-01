# LogiFlow end-to-end logistics completion

Demo-day pass. Routing was left as requested. The already tested single-distributor customer order (pay, pack, one trip, one driver, delivery OTP on that order number, delivered) is unchanged.

## What was already in place

- Customer orders stay one order per distributor. Payment is one M-Pesa STK or one Paystack charge per order. `payments.order_id` is unique, so one charge cannot cover three customer orders without a new payment table.
- Delivery OTP is already issued and confirmed on the order that is in transit. A trip stop points at one order.
- A distributor trip refuses an order from another organization. Several distributors therefore send several drivers to one customer. That is the isolation already in the trip service, and it matches the team decision for today.
- Manufacturer purchase orders, warehouse pick and pack, shipment groups, and trip creation already exist. A group previously had to contain at least two shipments, so one paid purchase order could not become a trip.
- Ledger, platform fee, and payout code were not changed.

## Changes

### Phone (`MyDistro`)

- Driver profile and edit profile read the signed-in driver from `GET /api/v1/drivers/me` and `GET /api/users/me`. The screen no longer shows the sample name Alex Mutua or the sample plate KDA 421X.
- Distributor and Factory / Manufacturer on the role picker open `https://logiflow-blush-eta.vercel.app/home` in the device browser.
- A cart with more than one distributor places one order and one existing payment per distributor, in sequence. Each order keeps its own delivery OTP. If a later supplier is not paid, items from suppliers already paid are removed from the cart. A cart with one distributor still places one order and one payment.

### Backend

- A manufacturer dispatch group may contain one shipment, or up to 50 that share origin and destination. `POST /api/v1/manufacturer/shipments/consolidations` with one ready shipment id creates the group. The existing trip create body (`vehicleId`, `driverId`, `manufacturerShipmentGroupIds`) then assigns that manufacturer's driver and vehicle. No migration.

## Not changed

- Routing URLs stay empty. Street-only trips still fail closed until those URLs are set.
- Payments, commission, ledger, and payout rules.
- Wholesale marketplace checkout remains behind its existing flag.
- One shared trip across distributors was not added.
- No live M-Pesa or Paystack charge was run in this pass.

## How to show it

1. Customer, one distributor: same path as the tested order.
2. Customer, several distributors: keep all items, pay each prompt in turn. Each distributor sees only its order, packs it, and dispatches its own driver. The customer tracks each order. The order becomes delivered only after that order's OTP.
3. Manufacturer: mark the shipment ready, create a consolidation with that one shipment id, create the trip with the manufacturer's driver and vehicle, then dispatch. The distributor receives that incoming shipment separately from its customer deliveries.
4. Phone: sign in as the driver and open Profile. The name and phone are that account. Manufacturer or Distributor on the role screen opens the hosted console.

## Checks

- Phone unit test `CustomerCheckoutTest` passed (`BUILD SUCCESSFUL`). It includes one order and one payment per supplier.
- Backend change is validation only (`min = 1`). No new Flyway version.
