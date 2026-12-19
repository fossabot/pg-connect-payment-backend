# PG Connect backend starter
[![FOSSA Status](https://app.fossa.com/api/projects/git%2Bgithub.com%2Fmounishmars%2Fpg-connect-payment-backend.svg?type=shield)](https://app.fossa.com/projects/git%2Bgithub.com%2Fmounishmars%2Fpg-connect-payment-backend?ref=badge_shield)


Spring Boot/PostgreSQL backend for the PG Connect Flutter starter. This is a
development foundation, **not production-ready software**. The Flutter app
connects its core login, discovery, booking, invoice and owner workflows to
these endpoints; other screens and production integrations remain incomplete.

## What is included

- Development-only phone OTP, opaque bearer sessions, profile and logout.
- Optional Firebase phone identity verification with account isolation and
  server-side revocation checks (requires separate Firebase configuration).
- Owner application and administrator approval.
- PG listing search, property/room/bed creation, owner booking approval,
  tenant booking history, rent invoices and owner dashboard totals.
- Test-mode Stripe PaymentIntent creation, native checkout support and
  server-verified payment updates.
- Owner-managed property photos, stored in the local PostgreSQL database for
  development, with a cover photo and ordering.
- Standard amenities, property search filters and user-specific saved PGs.

Owner approval is required before property management. **Legacy** booking requests are
pending until the owner approves them; approval rejects other pending requests
for the same bed. A customer may have only one pending or approved booking
per property, including across different rooms; other properties are independent.
Cancellation, rejection or completion releases the restriction once no other
active booking remains. Existing duplicate requests are not changed automatically;
resolve them before approving another request for that customer and property.
Approved bookings represent occupancy until completed.

## Instant booking and platform accounting (Razorpay test mode)

V8 adds an opt-in instant booking flow; existing pending requests are not
converted into paid bookings. Set `INSTANT_BOOKING_ENABLED=true` locally to
replace new requests with checkout. When off, the original request API/UI
remains available. Already-created checkout records still reconcile.

Configure these **backend-only** values securely in your local environment,
not in source, the app, or chat:

- `RAZORPAY_TEST_CHECKOUT_ENABLED=true`
- `RAZORPAY_KEY_ID` (must start with `rzp_test_`)
- `RAZORPAY_KEY_SECRET`
- `RAZORPAY_WEBHOOK_SECRET` for signed webhook delivery.

Live keys fail startup when checkout is enabled. Without test configuration,
checkout returns HTTP 503, explicitly; there is no fake payment fallback.
Configure a test webhook at `/api/v1/webhooks/razorpay`, including payment and
refund events. The raw body is HMAC-verified; payment amounts/currency/order
association are independently fetched and checked. Authorized payments are
captured only while checkout is valid. Polling every 30 seconds recovers
missed callbacks, uncertain order creation, late payments and pending refunds.
Captured payments after release, or after inventory becomes inactive, are
fully refunded without taking a bed from another resident.

All paths below start with `/api/v1` and require customer/owner authentication:

- `GET /booking-settings`: feature/test gates and business rules.
- `POST /customer/booking-checkouts`: `bedId`, `withFood`, `pricingVersion`,
  exact `moveInDate`, `idempotencyKey`. Move-in must be today through 7 days ahead;
  full configured positive advance is collected. A checkout holds inventory
  for ten minutes, not 24 hours. Each customer may hold only one checkout,
  and may have only one active request/checkout/booking per PG.
- `GET /customer/checkouts/{id}` and `POST /customer/checkouts/{id}/reconcile`:
  persisted payment, booking, expiry and refund status. Only verified capture
  marks a booking `APPROVED` (confirmed). Price snapshots are immutable.
- `POST /customer/checkouts/{id}/cancel`: releases inventory immediately.
  Before owner-recorded check-in, captured online advance is refunded in full,
  with no arbitrary cancellation fee. Late capture still triggers refund.
- `POST /customer/booking-enquiries`: `roomId`, `withFood`, `moveInDate`
  8-365 days ahead. No charge, inventory allocation or guarantee.
  Customer/owner `GET /{customer|owner}/booking-enquiries` lists enquiries.
- `POST /owner/walk-in-bookings`: `registrationId` (UUID for retries), `bedId`,
  `pricingVersion`, `withFood`, `moveInDate`, `residentName`, `residentPhone`,
  `paymentMethod` (`CASH`, `UPI`, `BANK`), `amountPaid` (advance received only),
  `paymentReference`. UPI/bank collections require a reference. Shared row
  locks and a database uniqueness constraint prevent online/walk-in overlap.
  These are owner-recorded payments, not platform cash. No unverified account
  linking or online rent invoice is created.
- `POST /owner/bookings/{id}/check-in`: record actual arrival, on/after the
  agreed move-in date. This releases advance credits for settlement.
- `POST /customer/rent-checkouts`: `invoiceId`, `idempotencyKey`; charges the
  server-calculated outstanding rent. An unfinished Stripe checkout and a
  Razorpay checkout cannot coexist for an invoice; resume/cancel the old one.
- `GET /owner/checkouts/{id}` and `POST /owner/checkouts/{id}/refund` with
  `amount`, `reason`: refund remaining captured funds. Pending refunds cannot
  overlap. Requests use durable refund IDs and gateway idempotency keys.
  Failed refunds reverse owner debits and remain visibly failed. Refunded rent
  reverses its proportionate commission without cumulative rounding gains.
  Rent invoices retain gross paid amounts; refunds are separate credit notes,
  not automatic new rent charges. Complete a departed resident's booking
  separately to free the bed.
- `GET /owner/settlement-statement`: ledger, held/eligible balance, reserve,
  debt and weekly test statements. `POST /admin/settlements/test-run?weekStart=YYYY-MM-DD`
  explicitly simulates a past/current Monday batch (test credentials required).

### Money rules and launch limitations

Commission is **5% of paid rent only**, including verified Stripe rent
payments. Advance/deposit and non-refundable advance portions earn no
commission. Online advances stay held until owner-recorded check-in. Weekly
simulation runs Monday at **09:00 Asia/Kolkata**, using that cutoff and the
current available balance, withholding a fixed **INR 1,000 per owner**. Refunds
reduce that owner's balance before payout; when funds have already been paid
out, the platform funds the refund and records the negative balance as owner
debt. Future credits recover debt before another payout. Another owner's
balance is never used in their ledger. No owner bank account is automatically
debited.

Every settlement is `TEST_SIMULATED`; **no bank transfer or live payment is
implemented**. Test gateway balance must still be funded for refunds to
process; a ledger debt is not an actual bank recovery. Refunds requested
outside this app require manual reconciliation. Gateway fees/taxes are not
charged to customers or silently deducted from owners in this test model.
Before launch, obtain marketplace/payment onboarding approval, define
fee/tax and funding arrangements, deposit custody and reserves, disputes,
statutory invoicing, payout authorization, verified walk-in account linking and abuse
limits. Ordinary payment refunds cannot handle indefinite deposit custody
(Razorpay's normal refund window is six months); implement an approved
long-term return mechanism before accepting long stays.

Backend integration tests use injected gateway doubles in an isolated
database, not real sandbox payments. Run with `PGCONNECT_INTEGRATION_TESTS=true`,
explicit test `DB_URL`/username/password, `SPRING_SQL_INIT_MODE=never` and
`SPRING_JPA_DEFER_DATASOURCE_INITIALIZATION=false`. Never point tests at the
original/shared database. Real device and actual Razorpay test-account
checkout/refund validation are required before release.

## Operational features (V9)

- Durable, user-scoped inbox notifications for booking status changes, verified
  payments and refund status changes. Database triggers create them in the same
  transaction as the business event; repeated gateway callbacks do not duplicate
  notifications. `GET /api/v1/notifications?page=0` returns 50 items, unread count
  and push configuration status. Mark one/all read with
  `POST /notifications/{id}/read` and `/notifications/read-all`.
- An hourly recovery job creates one reminder per unpaid invoice per India
  calendar day, starting three days before its due date, including overdue rent.
  Paid/void invoices are excluded. Disable scheduling in integration tests with
  `operations.jobs-enabled=false`; reminder tests invoke the job explicitly.
- Scoped payment/refund acknowledgements at `GET /receipts` and
  `/receipts/{PAYMENT|REFUND|STRIPE}/{id}`. Only verified captures, successful
  Stripe transactions and processed gateway refunds qualify. Every current
  record is test-mode, not a GST invoice; unpaid invoices and owner-recorded cash
  are never represented as gateway receipts. Flutter exports these as PDF.
- Customer/owner support tickets (`/support/tickets`, `/{id}`, `/{id}/messages`)
  and protected admin replies/status updates (`/admin/support/tickets`).
  Lists/messages are paginated in groups of 50. At most ten unresolved tickets
  per account. Configure real contact buttons with `PGCONNECT_SUPPORT_PHONE`
  (international number) and `PGCONNECT_SUPPORT_EMAIL`; empty values show an
  explicit not-configured message, with tickets still available.
- `GET/POST /account/deletion`: admin-reviewed requests, not instant deletion.
  `/admin/account-deletions/{id}` exposes blockers; `/{id}/review` accepts
  `decision` (`APPROVE`/`REJECT`) and `note`. Approval blocks active stays,
  unpaid invoices, open payments, pending refunds/settlements, owner balances
  and unreturned refundable advances. It anonymizes profile/support data,
  clears saves/enquiries/device tokens, deactivates owned listings and revokes
  access. Required booking, financial and audit records remain. Firebase users
  are disabled and refresh tokens revoked; their UID is retained to prevent
  re-registration of that disabled identity. Do not include sensitive details
  in review/audit notes. Legal retention periods, backup erasure and any
  externally held deposit/damage-deduction resolution need a launch policy.
- The mobile admin workspace uses existing server-controlled `is_admin` access:
  owner approvals, support, deletion reviews, read-only booking/payment/refund/
  simulated-settlement records and audit history. No public admin signup or live
  payout control. No role is granted by a client request.

### Device push configuration

For local development, Application Default Credentials can use an authorized
Google account instead of a downloaded service-account private key:

```bash
gcloud auth application-default login --project=pg-connect-test
gcloud auth application-default set-quota-project pg-connect-test
```

Complete sign-in yourself and keep the generated OAuth credential file private.
The current local runtime uses:

```bash
PGCONNECT_PUSH_ENABLED=true
PGCONNECT_PUSH_PROJECT_ID=pg-connect-test
GOOGLE_APPLICATION_CREDENTIALS="$HOME/.config/gcloud/application_default_credentials.json"
```

Keep the existing dedicated `pgconnect_dev` database, localhost binding, dev
profile and disabled automatic SQL seeding settings when restarting. User ADC
is for this local test, not a production service identity. Production should use
a minimally scoped managed service identity, appropriate FCM permissions and
secret/credential lifecycle controls. Never commit, display or share OAuth
tokens or credential-file contents. No new IAM grants or private keys are
created by this app.

Set `PGCONNECT_PUSH_ENABLED=true`, `PGCONNECT_PUSH_PROJECT_ID` and securely
provide Application Default Credentials for a Firebase project with Cloud
Messaging enabled. Never place service-account credentials in source or the
mobile app. Push can use development OTP locally; Firebase **authentication**
still cannot use the dev profile. The mobile build needs its matching Firebase
client configuration and `FIREBASE_PUSH_ENABLED=true` (see Flutter README).
User consent registers a scoped token at `POST /push-devices`; deletion and
logout remove tokens. Lock-screen messages are generic, containing no payment,
booking or support details.

A durable per-device delivery table retries transient errors five times, five
minutes apart, records terminal failure and removes unregistered tokens.
Multiple workers claim deliveries with row locks. Push is best-effort and may
duplicate after a crash following gateway acceptance; the inbox is canonical.
Only unread notifications from the last seven days and devices seen in the
last sixty days are dispatched. Disabled/missing configuration does not fake
delivery. Monitor `push_deliveries` failures and scheduler logs.
Real Firebase sends have been verified with the local Android emulator,
including the foreground banner, background system notification and tap-to-inbox
navigation. Normal terminated-process delivery, physical phones and iOS/APNs
remain separate validation requirements.

## Local setup

Requires Java 21+, Maven, and PostgreSQL 15+. Create a dedicated database and
configure `DB_URL`, `DB_USERNAME`, and `DB_PASSWORD`. Flyway runs the schema
migrations automatically. Stripe settings are `STRIPE_API_KEY` and
`STRIPE_WEBHOOK_SECRET`; keep keys in a secrets manager or local environment,
never in source code or a mobile app. Prefer a minimally scoped restricted key.

Run locally with `SPRING_PROFILES_ACTIVE=dev mvn spring-boot:run`. **The dev
profile returns OTP codes in API responses and must never be enabled in a
deployed or publicly accessible environment.** It does not send SMS.

The `dev` profile also seeds four fictional PG listings (two in Chennai and two
in Bengaluru), eight rooms with food/no-food pricing, advance/refund terms,
16 beds and amenities. Demo accounts have two legacy bookings, an
owner-recorded cash walk-in, saved stays, an unpaid invoice and a future enquiry.
No gateway-confirmed payments or platform ledger credits are fabricated.
The seed data is idempotent and is not
loaded by other profiles. In the Flutter app, sign in with `+15555550102` to
see the populated customer screens, or `+15555550101` to see owner screens.
Use `+919876543210` for a customer with no active bookings, ready to explore or
book. Use the development OTP displayed in the app; no SMS is sent.
Any other phone number can be used to explore as a new customer.
The current local `pgconnect_dev` also has an explicitly approved demo admin,
`+15555550104`; use the displayed development OTP and open Profile ->
Admin workspace. This account was created locally, not by the automatic seed
or a public registration endpoint. A fictional support ticket with an admin
reply is available for the clean customer to exercise the support/inbox flow.
The local backend is normally run with SQL initialization disabled to avoid
reseeding during restarts; deliberate data resets must preserve Flyway history
and the amenity catalog and must never target the original/shared database.

## Firebase phone authentication

Use a **fresh separate database** and a separate Firebase project for each
environment. Set `PGCONNECT_FIREBASE_ENABLED=true` and
`PGCONNECT_FIREBASE_PROJECT_ID` to the exact Firebase project ID. Supply
Application Default Credentials securely using the hosting platform's
service identity, with permissions to verify and manage Firebase Auth users.
For local testing use a separately provisioned credential file referenced by
`GOOGLE_APPLICATION_CREDENTIALS`; never commit, paste or embed it in the app.
The backend fails startup if Firebase and the `dev` profile are both enabled
or if the Firebase Auth emulator is configured.

The app sends a Firebase ID token as the bearer token. The backend verifies
its signature, issuer, audience, expiration, phone provider and revocation
status and checks that its Firebase UID and verified phone match the database.
First sign-in calls `POST /api/v1/auth/firebase/register` with `fullName`;
the verified UID is registered as an ordinary user. A phone number belonging to
an existing account is **not** automatically linked; it requires manual review.
Owner/admin access still comes only from the backend database.
`POST /api/v1/auth/logout` revokes Firebase refresh tokens for **all devices**.
Firebase token checks require connectivity to Google; outages fail closed.

This integration is not yet a production security review. Configure HTTPS,
abuse/rate limits, account recovery and phone-number reassignment procedures,
admin access controls, monitoring, backups and secrets management before
deployment. Phone authentication depends on Firebase availability and SMS
pricing/quotas. Firebase phone sign-in sends phone numbers to Google for abuse
prevention; review consent and privacy requirements before launch.

## Swagger UI

When the backend is running, open
http://localhost:8080/swagger-ui/index.html (or replace `8080` with `SERVER_PORT`).
The OpenAPI JSON is at http://localhost:8080/v3/api-docs. In the dev profile,
use `/auth/dev/otp` and `/auth/dev/verify`, then click **Authorize** and enter
the returned `accessToken` without the `Bearer` prefix. Owner and admin routes
also require their corresponding server-side approval. The development OTP
routes appear in the documentation only when the dev profile is active.

Swagger and the API specification are publicly accessible to anyone who can
reach the server; restrict access at the network or deployment layer if needed.

### Try the API

All paths start with `/api/v1`. Requests and responses use JSON. Except for
property search/details, the amenities catalog, dev OTP and signed payment webhooks, requests require
`Authorization: Bearer <accessToken>`. Firebase registration also requires a
verified Firebase ID token.

1. `POST /auth/dev/otp` with `{"phone":"+919876543210"}`; use the returned
   development code in `POST /auth/dev/verify` with
   `{"phone":"+919876543210","code":"<code>","fullName":"Name"}`. Use the
   returned token for the other requests. `GET /me` returns identity, owner
   application status and owner/admin flags. `PUT /me` accepts `fullName`;
   `POST /auth/logout` revokes the current session.
2. `POST /owner-applications` with `{"displayName":"My PG"}`. An existing
   administrator can list `GET /admin/owner-applications` and approve or reject
   via `POST /admin/owner-applications/{id}/approve` or `/reject`. For local
   development only, create the first admin by setting `users.is_admin = true`
   for that user directly in the local database. There is no public admin
   bootstrap API.
3. An approved owner can `POST /owner/properties` with `name`, `description`,
   `address`, `area`, `city`, and `active`; add rooms with
   `POST /owner/properties/{id}/rooms` (`name`, `monthlyRent`) and beds with
   `POST /owner/rooms/{id}/beds` (`label`). List owner properties with
   `GET /owner/properties`, edit with `PUT /owner/properties/{id}`, and inspect
   inventory with `GET /owner/properties/{id}/rooms`. Edit rooms with
   `PUT /owner/rooms/{id}` (`name`, `monthlyRent`, `active`) and beds with
   `PUT /owner/beds/{id}` (`label`, `active`). Inactive inventory is hidden
   from discovery; existing approved occupancies remain recorded.
4. Customers can search `GET /properties?query=Chennai&offset=0` or use
   `GET /properties?priorityCity=Chennai` to show that city's results first
   without excluding other cities. Priority is applied before pagination and
   preserves all search filters; Bangalore/Bengaluru and Madras/Chennai are
   treated as aliases. No coordinates are required.
   Customers can view
   `GET /properties/{id}`. Property details include `requestedBedIds` for the
   authenticated user's pending requests, and `activeBookings` contains their
   pending and approved bookings with room and bed labels (both are empty for
   anonymous visitors). Requests that violate the one-bed-per-property rule
   return HTTP 409 with code `ACTIVE_BOOKING_EXISTS`.
   Request an available bed using
   `POST /customer/bookings` with `{"bedId":"<uuid>"}`. Owners list
   `/owner/bookings` and approve, reject or complete through
   `POST /owner/bookings/{id}/{approve|reject|complete}`. Customers list
   `/customer/bookings` and cancel pending requests at
   `POST /customer/bookings/{id}/cancel`.
5. Owners create invoices with `POST /owner/invoices`, e.g.
   `{"bookingId":"<uuid>","amount":8000.00,"dueDate":"2026-12-01"}`.
   Invoices are listed at `/owner/invoices` and `/customer/invoices`;
   `/owner/dashboard` returns totals.
6. Owners can manage photos at `/owner/properties/{id}/photos`: upload a
   multipart `file`, list, delete, set a cover at `/{photoId}/cover`, or
   reorder with `PUT /order` and `{"photoIds":["<uuid>","<uuid>"]}`.
   The first image is the cover. Public photo lists and image bytes are at
   `/properties/{id}/photos` and `/properties/{id}/photos/{photoId}` for
   active properties only. Uploads are limited to 10 JPEG/PNG images per
   property, 5 MiB and 16 megapixels per image.
7. `GET /amenities` lists the standard catalog. Approved owners can read and
   replace a property's selections via `GET` and `PUT
   /owner/properties/{id}/amenities` with `{"codes":["wifi","parking"]}`.
   Search supports `query`, `maxRent`, `availableOnly`, repeated `amenity`
   parameters and `offset`. Rent and availability must match the same room;
   all selected amenities must be present. Results are returned in pages of
   50, with an offset of at most 10000.
8. Authenticated users can list `GET /customer/saved-properties`, save an
   active property with `POST /customer/saved-properties/{id}` and remove it
   with `DELETE` on the same path. Inactive properties are hidden from the list.

Photo bytes are stored in PostgreSQL, alongside metadata, for local development.
This increases database and backup size; use durable object storage and review
access, backups and moderation before production. Uploaded image metadata is
not stripped, so owners should remove location information before uploading.

The existing payment-order endpoint, `POST /customer/rent/payments`, now uses
the bearer session rather than the old caller-controlled
`X-Authenticated-User` header. It requires an `Idempotency-Key` header and
`invoiceId`, `amount`, and `customerEmail` in the body. The response includes
the Stripe client secret as `paymentSessionId`. Do not log or expose it to
other users.

### Room pricing and advance disclosure

Room creation/update accepts `monthlyRent` (without food), optional
`monthlyRentWithFood` (total including food), `advanceAmount`,
`refundableAdvance`, `nonRefundableReason` and `refundTerms`. Omitted advance
amounts default to zero for compatibility with existing rooms. Room updates
replace these fields; clients editing configured pricing must send the full
breakdown. Amounts use decimal INR values with at most two fractional digits.
The food price must be at least the base rent, the refundable portion cannot
exceed the advance, and positive advances require refund/payment terms.
A non-refundable portion requires a reason.

Property details and owner inventory expose the breakdown and `pricingVersion`.
`POST /customer/bookings` accepts `bedId`, `withFood` and `pricingVersion`;
the version is required when food pricing or an advance is configured.
Changed pricing returns HTTP 409 with `code: PRICING_CHANGED`, without creating
a request. Prices are read and locked on the server, not accepted from the client.
New bookings snapshot the selected rent, food choice, advance breakdown and terms;
customer and owner booking lists return these agreed values even after room edits.
Legacy bookings keep unknown pricing as null rather than inventing a snapshot.
This is a disclosure/request feature, not advance collection or refund processing;
existing rent invoices and Stripe checkout are unchanged.

### Stripe test checkout

Checkout is disabled by default. To enable it locally, configure a Stripe
sandbox test API key, its webhook signing secret, and
`STRIPE_TEST_CHECKOUT_ENABLED=true`, then restart the backend. The backend
rejects live-mode keys when this flag is enabled. Never share keys or put them
in source code; prefer a restricted key with the required permissions.
Forward sandbox events with Stripe CLI:

```bash
stripe listen --events payment_intent.succeeded --forward-to localhost:8081/api/v1/webhooks/stripe
```

Set `STRIPE_WEBHOOK_SECRET` to the signing secret for that forwarding session
and restart the backend after setting it. Signed `payment_intent.succeeded`
events cause the server to retrieve the PaymentIntent from Stripe, validate it,
and atomically update the invoice and payment transaction. The app can also
request reconciliation; a checkout callback alone never marks an invoice paid.
Only one payment may be open for an invoice at a time; it can be resumed or
cancelled after Stripe confirms cancellation.

The Flutter app additionally needs its sandbox **publishable** key and explicit
test flag; see its README. This flow charges the platform Stripe account; it
does not pay owners. Stripe CLI forwarding and real sandbox checkout still need
to be tested with the account's own sandbox configuration.

## Important gaps

- Stripe checkout is test-only. Stripe-specific refund/dispute integration and
  production security remain incomplete; verified Stripe rent uses the shared
  owner ledger. Do not enable live payments.
- Stripe Connect onboarding, settlement, refunds, ledger and reconciliation
  are not implemented. Existing payment-related database tables are not proof
  that these workflows exist.
- Production authentication validation, authorization review, rate limiting,
  production media storage, real device push validation, subscriptions,
  statutory tax invoicing and advanced inventory management remain incomplete.
  V9 supplies the test operational APIs/mobile screens, not a production launch
  guarantee.
- Migration V2 creates a unique owner-per-user index; inspect and resolve any
  duplicate owner profiles before applying it to an existing database.
- Migration V3 enforces one open Stripe order per invoice; resolve duplicate
  open orders before migrating an existing database.
- Historical setup and migration guides may describe the previous Cashfree
  starter or outdated Stripe steps; this README describes the current core API.

## Tests

`mvn test` runs the unit tests. PostgreSQL integration tests are opt-in and
must use a disposable database:

```bash
PGCONNECT_INTEGRATION_TESTS=true \
DB_URL=jdbc:postgresql://localhost:5432/pgconnect_test \
DB_USERNAME=your_test_user DB_PASSWORD=your_test_password mvn test
```

The tests exercise development OTP, authorization, owner approval, bookings,
and invoice isolation, signature verification, payment validation and
idempotency. They do not exercise Stripe network calls or a real sandbox webhook.


## License
[![FOSSA Status](https://app.fossa.com/api/projects/git%2Bgithub.com%2Fmounishmars%2Fpg-connect-payment-backend.svg?type=large)](https://app.fossa.com/projects/git%2Bgithub.com%2Fmounishmars%2Fpg-connect-payment-backend?ref=badge_large)