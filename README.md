# Payment service

Payments for rides, refunds, a double-entry ledger, driver earnings and invoices for companies. The payment provider is a mock for now: no real money and no card details.

Part of a ride-hailing backend built from microservices. [uber-springboot-platform](https://github.com/vdroid1331/uber-springboot-platform) has the overview, the infrastructure and the scripts that start everything.

## API

Every call needs a token, which this service checks itself. Riders, drivers and staff are identified by the token, never by an ID in the request. All amounts are whole numbers of the smallest unit of a currency (`INR`, `AED` or `GBP`). Fields are called `...Paise` for all three.

| Path under `/api/v1/payments` | Who |
|---|---|
| `GET /bookings/{bookingId}` | The ride's rider and driver, and staff with `payment:view` |
| `GET /` | Riders see their own payments, staff with `payment:view` see all |
| `POST /bookings/{bookingId}/orders` | The rider: start paying. Needs `Idempotency-Key` |
| `POST /mock-checkout/{orderId}` | The rider: choose `SUCCEED`, `FAIL`, `TIME_OUT` or `LOSE_WEBHOOK` |
| `POST /bookings/{bookingId}/cash` | The driver, for a cash ride |
| `GET /earnings` | The driver: totals, and what is owed, for each currency |
| `GET /earnings/days?days=7` | The driver: earnings, commission and cash per day (in the time zone of the currency), up to 92 days |
| `GET /search`, `/export` | Staff with `payment:view`: search, or download as CSV |
| `GET /bookings/{bookingId}/details` | Staff with `payment:view`: orders, provider messages, refunds and ledger entries |
| `POST /bookings/{bookingId}/refunds` | Staff with `support:handle` or `refund:approve`. Needs `Idempotency-Key` |
| `GET /refunds?status=REQUESTED`, `POST /refunds/{id}/approve`, `.../reject` | Staff with `refund:approve` |
| `GET /ledger` | Staff with `payment:view` |
| `GET /invoices/mine` | Administrators of a company: its invoices, and what is not on one yet |
| `GET /invoices/{id}`, `/invoices/{id}/export` | The same, and staff with `payment:view`. The export is a CSV file with every ride |
| `GET /invoices` | Staff with `payment:view` |
| `POST /invoices`, `/invoices/{id}/paid` | Staff with `refund:approve`: write one before the month ends, and note that it was paid |

`GET` lists for staff take `page`, `size` (up to 100), `sort` (`-createdAt` for the newest first) and filters.

Approving a refund needs a recent authenticator code. With the switch `REFUND_BY_TWO_PEOPLE`, whoever asked for it cannot approve it. Requests and decisions go into the audit log.

`POST /internal/bookings/{bookingId}/refund-requests` is for the support service, when a rider asks in the chat. It creates a request that staff decide on, at most one per ride, and never pays anything. It is not reachable through the gateway.

`POST /webhooks/{provider}` is for the provider. It is not reachable through the gateway, and needs a valid signature.

API docs: `/swagger-ui.html` while it runs.

## How a payment works

```mermaid
sequenceDiagram
  participant Booking
  participant Payment
  actor Rider
  participant Provider
  Booking->>Payment: payment.requested (amount from the ride)
  Rider->>Payment: POST orders
  Payment->>Provider: create order
  Rider->>Provider: checkout
  Provider->>Payment: signed webhook
  Note over Payment: PAID and the ledger entries, in one transaction
  Payment->>Booking: payment.status
```

`PENDING` becomes `PAID` or `FAILED`. A failed payment can be tried again. A paid one can become `PARTIALLY_REFUNDED` or `REFUNDED`.

What keeps it correct:

| If this happens | Then |
|---|---|
| The rider taps twice | Both taps get the same order, by idempotency key or because it is still open |
| A webhook arrives twice | The provider's event ID is stored once, so the second one does nothing |
| A webhook is forged or changed | The HMAC signature does not match: 401 |
| The amount or currency is wrong | It is logged and ignored |
| A webhook never arrives | A job asks the provider after a minute, and gives up after 15 |
| It arrives after that | It still counts. If the rider paid again meanwhile, the second payment is returned |
| The service stops during a refund | The job repeats it with the same key, so the provider refunds once |

Every change locks the payment first, so two of them never overlap.

## Ledger

Each payment and refund adds entries that sum to zero in their currency, on the accounts `PROVIDER`, `DRIVER_CASH`, `DRIVER`, `COMMISSION`, `PROMOTION` (discounts), `BUSINESS` (what companies owe) and `BANK` (what they transferred). Entries are never changed: database triggers refuse it, and a refund adds reversing entries. The platform keeps 20 % (`payments.commission`). A driver's earnings are the sum of their entries. After a cash ride they owe the commission.

The sum of all refunds can never be more than the payment. Cash payments cannot be refunded through the provider.

## Vouchers and companies

The platform pays the discount of a voucher, so the driver earns from the full price.

When a company pays, the driver gets their share at once and the company owes the fare. Each month (in India) a job puts all new entries of a company on an invoice. An entry can only be on one invoice, and refunds appear on the next one.

## Another provider

Implement `PaymentProvider`: create an order, look it up, verify a webhook, refund. `MockPaymentProvider` and its checkout do not exist in the `production` profile, so the service does not start there until a real provider is added.

## Settings

`PAYMENT_WEBHOOK_SECRET` signs the mock's webhooks. `scripts/create-secrets.sh` in the platform repo creates it.

## Run

Java 25 and Docker are needed, and [UberSpringboot-Common](https://github.com/vdroid1331/UberSpringboot-Common) cloned next to this folder as `UberCommon`. It uses MySQL and Kafka.

```bash
./gradlew build
```

builds it and runs the tests, which start their own containers. To run it with everything else, use `scripts/start-all.sh` in the platform repo. It listens on port 7478.
