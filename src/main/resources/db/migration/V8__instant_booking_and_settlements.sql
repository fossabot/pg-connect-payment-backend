ALTER TABLE bookings DROP CONSTRAINT bookings_status_check;
ALTER TABLE bookings ALTER COLUMN tenant_user_id DROP NOT NULL;
ALTER TABLE bookings
  ADD COLUMN booking_source VARCHAR(20) NOT NULL DEFAULT 'LEGACY' CHECK (booking_source IN ('LEGACY','ONLINE','WALK_IN')),
  ADD COLUMN move_in_date DATE,
  ADD COLUMN hold_expires_at TIMESTAMPTZ,
  ADD COLUMN checked_in_at TIMESTAMPTZ,
  ADD COLUMN resident_name VARCHAR(150),
  ADD COLUMN resident_phone VARCHAR(20),
  ADD COLUMN offline_payment_method VARCHAR(20),
  ADD COLUMN offline_amount_paid NUMERIC(14,2),
  ADD COLUMN offline_payment_reference VARCHAR(150),
  ADD CONSTRAINT bookings_resident_identity CHECK
    ((booking_source='WALK_IN' AND tenant_user_id IS NULL AND resident_name IS NOT NULL AND resident_phone IS NOT NULL)
     OR (booking_source<>'WALK_IN' AND tenant_user_id IS NOT NULL)),
  ADD CONSTRAINT bookings_status_check CHECK (status IN ('PENDING','PAYMENT_PENDING','APPROVED','REJECTED','CANCELLED','COMPLETED'));
CREATE UNIQUE INDEX idx_bookings_allocated_bed ON bookings(bed_id) WHERE status IN ('APPROVED','PAYMENT_PENDING');

CREATE TABLE marketplace_checkouts (
  id UUID PRIMARY KEY,
  customer_id UUID NOT NULL REFERENCES users(id),
  booking_id UUID UNIQUE REFERENCES bookings(id),
  invoice_id UUID REFERENCES rent_invoices(id),
  idempotency_key VARCHAR(100) NOT NULL,
  amount NUMERIC(14,2) NOT NULL CHECK (amount > 0),
  gateway_order_id VARCHAR(100) UNIQUE,
  gateway_payment_id VARCHAR(100) UNIQUE,
  status VARCHAR(20) NOT NULL DEFAULT 'CREATING' CHECK (status IN ('CREATING','OPEN','PAID','CANCELLED')),
  last_reconciled_at TIMESTAMPTZ,
  created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  UNIQUE(customer_id,idempotency_key),
  CHECK ((booking_id IS NULL) <> (invoice_id IS NULL))
);
CREATE UNIQUE INDEX idx_marketplace_open_invoice ON marketplace_checkouts(invoice_id) WHERE status IN ('CREATING','OPEN');

CREATE TABLE marketplace_refunds (
  id UUID PRIMARY KEY,
  checkout_id UUID NOT NULL REFERENCES marketplace_checkouts(id),
  amount NUMERIC(14,2) NOT NULL CHECK (amount > 0),
  reason VARCHAR(1000) NOT NULL,
  owner_debit BOOLEAN NOT NULL,
  commission_return NUMERIC(14,2) NOT NULL DEFAULT 0,
  status VARCHAR(20) NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING','PROCESSED','FAILED')),
  gateway_refund_id VARCHAR(100) UNIQUE,
  created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX idx_marketplace_pending_refund ON marketplace_refunds(checkout_id) WHERE status='PENDING';

CREATE TABLE booking_enquiries (
  id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  customer_id UUID NOT NULL REFERENCES users(id),
  room_id UUID NOT NULL REFERENCES rooms(id),
  move_in_date DATE NOT NULL,
  with_food BOOLEAN NOT NULL,
  created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  UNIQUE(customer_id,room_id,move_in_date)
);

CREATE TABLE owner_ledger (
  id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  owner_id UUID NOT NULL REFERENCES owner_profiles(id),
  booking_id UUID REFERENCES bookings(id),
  event_key VARCHAR(150) NOT NULL UNIQUE,
  kind VARCHAR(40) NOT NULL,
  amount NUMERIC(14,2) NOT NULL,
  eligible_at TIMESTAMPTZ,
  created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_owner_ledger_balance ON owner_ledger(owner_id,eligible_at);
CREATE TABLE marketplace_settlements (
  id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  owner_id UUID NOT NULL REFERENCES owner_profiles(id),
  week_start DATE NOT NULL,
  amount NUMERIC(14,2) NOT NULL CHECK (amount > 0),
  status VARCHAR(30) NOT NULL CHECK (status='TEST_SIMULATED'),
  created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  UNIQUE(owner_id,week_start)
);
