ALTER TABLE rooms
  ADD COLUMN monthly_rent_with_food NUMERIC(14,2),
  ADD COLUMN advance_amount NUMERIC(14,2) NOT NULL DEFAULT 0,
  ADD COLUMN refundable_advance NUMERIC(14,2) NOT NULL DEFAULT 0,
  ADD COLUMN non_refundable_reason VARCHAR(500) NOT NULL DEFAULT '',
  ADD COLUMN refund_terms VARCHAR(2000) NOT NULL DEFAULT '',
  ADD COLUMN pricing_version INTEGER NOT NULL DEFAULT 0,
  ADD CONSTRAINT rooms_food_price CHECK (monthly_rent_with_food IS NULL OR monthly_rent_with_food >= monthly_rent),
  ADD CONSTRAINT rooms_advance_breakdown CHECK (advance_amount >= 0 AND refundable_advance >= 0 AND refundable_advance <= advance_amount),
  ADD CONSTRAINT rooms_advance_terms CHECK (advance_amount = 0 OR length(trim(refund_terms)) > 0),
  ADD CONSTRAINT rooms_non_refundable_reason CHECK (advance_amount = refundable_advance OR length(trim(non_refundable_reason)) > 0);

-- Leave historical bookings unknown rather than inventing agreed prices.
ALTER TABLE bookings
  ADD COLUMN with_food BOOLEAN,
  ADD COLUMN monthly_rent NUMERIC(14,2),
  ADD COLUMN advance_amount NUMERIC(14,2),
  ADD COLUMN refundable_advance NUMERIC(14,2),
  ADD COLUMN non_refundable_reason VARCHAR(500),
  ADD COLUMN refund_terms VARCHAR(2000),
  ADD COLUMN pricing_version INTEGER,
  ADD CONSTRAINT bookings_advance_breakdown CHECK (advance_amount >= 0 AND refundable_advance >= 0 AND refundable_advance <= advance_amount);
