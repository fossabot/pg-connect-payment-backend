INSERT INTO users (id, full_name, phone_number)
VALUES ('10000000-0000-0000-0000-000000000001', 'PG Connect Demo Owner', '+15555550101')
ON CONFLICT (phone_number) DO UPDATE SET full_name = EXCLUDED.full_name;

INSERT INTO users (id, full_name, phone_number)
VALUES ('10000000-0000-0000-0000-000000000002', 'PG Connect Demo Resident', '+15555550102')
ON CONFLICT (phone_number) DO UPDATE SET full_name = EXCLUDED.full_name;

INSERT INTO users (id, full_name, phone_number)
VALUES ('10000000-0000-0000-0000-000000000003', 'PG Connect Test Customer', '+919876543210')
ON CONFLICT (phone_number) DO UPDATE SET full_name = EXCLUDED.full_name;

INSERT INTO owner_profiles (id, user_id, display_name)
SELECT '20000000-0000-0000-0000-000000000001', id, 'PG Connect Demo Owner'
FROM users WHERE phone_number = '+15555550101'
ON CONFLICT (id) DO NOTHING;

INSERT INTO owner_applications (id, user_id, display_name, status)
VALUES ('21000000-0000-0000-0000-000000000001',
  '10000000-0000-0000-0000-000000000001', 'PG Connect Demo Owner', 'APPROVED')
ON CONFLICT (user_id) DO NOTHING;

INSERT INTO properties (id, owner_id, name, description, address, area, city)
VALUES
  ('30000000-0000-0000-0000-000000000001', '20000000-0000-0000-0000-000000000001',
   'Marina Garden PG', 'Fictional demo PG with bright furnished rooms, a study lounge and optional home-style meals.',
   '12 Garden Street, Adyar', 'Adyar', 'Chennai'),
  ('30000000-0000-0000-0000-000000000002', '20000000-0000-0000-0000-000000000001',
   'OMR Comfort Stay', 'Fictional demo PG with shared rooms, housekeeping and optional meals near the IT corridor.',
   '24 Lake Road, Thoraipakkam', 'Thoraipakkam', 'Chennai'),
  ('30000000-0000-0000-0000-000000000003', '20000000-0000-0000-0000-000000000001',
   'Indiranagar Green House', 'Fictional demo PG with comfortable furnished rooms, power backup and optional meals.',
   '18 Park Lane, Indiranagar', 'Indiranagar', 'Bengaluru'),
  ('30000000-0000-0000-0000-000000000004', '20000000-0000-0000-0000-000000000001',
   'HSR Courtyard Living', 'Fictional demo PG with quiet rooms, secure parking and both food and no-food room options.',
   '32 Courtyard Road, Sector 2', 'HSR Layout', 'Bengaluru')
ON CONFLICT (id) DO NOTHING;

INSERT INTO rooms (id, property_id, name, monthly_rent, monthly_rent_with_food,
  advance_amount, refundable_advance, non_refundable_reason, refund_terms)
VALUES
  ('40000000-0000-0000-0000-000000000001', '30000000-0000-0000-0000-000000000001', 'Twin sharing', 8500, 10500, 15000, 12000,
   'One-time joining fee, applicable after check-in.',
   'Before check-in: full advance refund. After departure: refundable portion returned within 7 working days, subject to unpaid dues and documented damage deductions.'),
  ('40000000-0000-0000-0000-000000000002', '30000000-0000-0000-0000-000000000001', 'Single room', 14500, 16500, 22000, 20000,
   'One-time joining fee, applicable after check-in.',
   'Before check-in: full advance refund. After departure: refundable portion returned within 7 working days, subject to unpaid dues and documented damage deductions.'),
  ('40000000-0000-0000-0000-000000000003', '30000000-0000-0000-0000-000000000002', 'Triple sharing', 7800, 9800, 12000, 10000,
   'One-time joining fee, applicable after check-in.',
   'Before check-in: full advance refund. After departure: refundable portion returned within 7 working days, subject to unpaid dues and documented damage deductions.'),
  ('40000000-0000-0000-0000-000000000004', '30000000-0000-0000-0000-000000000002', 'Twin sharing', 11200, 13200, 18000, 15000,
   'One-time joining fee, applicable after check-in.',
   'Before check-in: full advance refund. After departure: refundable portion returned within 7 working days, subject to unpaid dues and documented damage deductions.'),
  ('40000000-0000-0000-0000-000000000005', '30000000-0000-0000-0000-000000000003', 'Twin sharing', 9200, 11200, 16000, 14000,
   'One-time joining fee, applicable after check-in.',
   'Before check-in: full advance refund. After departure: refundable portion returned within 7 working days, subject to unpaid dues and documented damage deductions.'),
  ('40000000-0000-0000-0000-000000000006', '30000000-0000-0000-0000-000000000003', 'Single room', 15800, 17800, 25000, 23000,
   'One-time joining fee, applicable after check-in.',
   'Before check-in: full advance refund. After departure: refundable portion returned within 7 working days, subject to unpaid dues and documented damage deductions.'),
  ('40000000-0000-0000-0000-000000000007', '30000000-0000-0000-0000-000000000004', 'Triple sharing', 7400, 9400, 10000, 10000,
   '',
   'Before check-in: full advance refund. After departure: advance returned within 7 working days, subject to unpaid dues and documented damage deductions. No joining fee.'),
  ('40000000-0000-0000-0000-000000000008', '30000000-0000-0000-0000-000000000004', 'Twin sharing (no food)', 9900, NULL, 15000, 12000,
   'One-time joining fee, applicable after check-in.',
   'Food is not provided for this room. Before check-in: full advance refund. After departure: refundable portion returned within 7 working days, subject to unpaid dues and documented damage deductions.')
ON CONFLICT (id) DO NOTHING;

INSERT INTO beds (id, room_id, label)
VALUES
  ('50000000-0000-0000-0000-000000000001', '40000000-0000-0000-0000-000000000001', 'Bed A'),
  ('50000000-0000-0000-0000-000000000002', '40000000-0000-0000-0000-000000000001', 'Bed B'),
  ('50000000-0000-0000-0000-000000000003', '40000000-0000-0000-0000-000000000002', 'Room 201'),
  ('50000000-0000-0000-0000-000000000004', '40000000-0000-0000-0000-000000000003', 'Bed A'),
  ('50000000-0000-0000-0000-000000000005', '40000000-0000-0000-0000-000000000003', 'Bed B'),
  ('50000000-0000-0000-0000-000000000006', '40000000-0000-0000-0000-000000000003', 'Bed C'),
  ('50000000-0000-0000-0000-000000000007', '40000000-0000-0000-0000-000000000004', 'Bed A'),
  ('50000000-0000-0000-0000-000000000008', '40000000-0000-0000-0000-000000000004', 'Bed B'),
  ('50000000-0000-0000-0000-000000000009', '40000000-0000-0000-0000-000000000005', 'Bed A'),
  ('50000000-0000-0000-0000-000000000010', '40000000-0000-0000-0000-000000000005', 'Bed B'),
  ('50000000-0000-0000-0000-000000000011', '40000000-0000-0000-0000-000000000006', 'Room 302'),
  ('50000000-0000-0000-0000-000000000012', '40000000-0000-0000-0000-000000000007', 'Bed A'),
  ('50000000-0000-0000-0000-000000000013', '40000000-0000-0000-0000-000000000007', 'Bed B'),
  ('50000000-0000-0000-0000-000000000014', '40000000-0000-0000-0000-000000000007', 'Bed C'),
  ('50000000-0000-0000-0000-000000000015', '40000000-0000-0000-0000-000000000008', 'Bed A'),
  ('50000000-0000-0000-0000-000000000016', '40000000-0000-0000-0000-000000000008', 'Bed B')
ON CONFLICT (id) DO NOTHING;

INSERT INTO bookings (id, tenant_user_id, bed_id, status, with_food, monthly_rent,
  advance_amount, refundable_advance, non_refundable_reason, refund_terms, pricing_version)
SELECT sample.id, sample.tenant_id, b.id, sample.status, sample.with_food,
  CASE WHEN sample.with_food THEN r.monthly_rent_with_food ELSE r.monthly_rent END,
  r.advance_amount, r.refundable_advance, r.non_refundable_reason, r.refund_terms, r.pricing_version
FROM (VALUES
  ('60000000-0000-0000-0000-000000000001'::uuid, '10000000-0000-0000-0000-000000000002'::uuid,
   '50000000-0000-0000-0000-000000000001'::uuid, 'APPROVED', TRUE),
  ('60000000-0000-0000-0000-000000000002'::uuid, '10000000-0000-0000-0000-000000000002'::uuid,
   '50000000-0000-0000-0000-000000000004'::uuid, 'PENDING', FALSE)
) AS sample(id, tenant_id, bed_id, status, with_food)
JOIN beds b ON b.id=sample.bed_id JOIN rooms r ON r.id=b.room_id
ON CONFLICT (id) DO NOTHING;

INSERT INTO bookings (id, bed_id, status, booking_source, move_in_date, checked_in_at,
  resident_name, resident_phone, with_food, monthly_rent, advance_amount, refundable_advance,
  non_refundable_reason, refund_terms, pricing_version, offline_payment_method,
  offline_amount_paid, offline_payment_reference)
SELECT '60000000-0000-0000-0000-000000000003', b.id, 'APPROVED', 'WALK_IN',
  CURRENT_DATE-2, now()-interval '2 days', 'Demo Walk-in Guest', '+15555550103',
  TRUE, r.monthly_rent_with_food, r.advance_amount, r.refundable_advance,
  r.non_refundable_reason, r.refund_terms, r.pricing_version, 'CASH', r.advance_amount, 'DEMO-CASH-001'
FROM beds b JOIN rooms r ON r.id=b.room_id
WHERE b.id='50000000-0000-0000-0000-000000000009'
ON CONFLICT (id) DO NOTHING;

INSERT INTO rent_invoices
  (id, invoice_number, tenant_user_id, owner_id, property_id, total_amount, due_date)
VALUES
  ('70000000-0000-0000-0000-000000000001', 'SAMPLE-INV-2026-001',
   '10000000-0000-0000-0000-000000000002', '20000000-0000-0000-0000-000000000001',
   '30000000-0000-0000-0000-000000000001', 10500, CURRENT_DATE + 7)
ON CONFLICT (id) DO NOTHING;

INSERT INTO property_amenities (property_id, amenity_code)
VALUES
  ('30000000-0000-0000-0000-000000000001', 'wifi'),
  ('30000000-0000-0000-0000-000000000001', 'meals'),
  ('30000000-0000-0000-0000-000000000001', 'laundry'),
  ('30000000-0000-0000-0000-000000000002', 'wifi'),
  ('30000000-0000-0000-0000-000000000002', 'meals'),
  ('30000000-0000-0000-0000-000000000002', 'air_conditioning'),
  ('30000000-0000-0000-0000-000000000002', 'housekeeping'),
  ('30000000-0000-0000-0000-000000000003', 'wifi'),
  ('30000000-0000-0000-0000-000000000003', 'meals'),
  ('30000000-0000-0000-0000-000000000003', 'power_backup'),
  ('30000000-0000-0000-0000-000000000004', 'wifi'),
  ('30000000-0000-0000-0000-000000000004', 'meals'),
  ('30000000-0000-0000-0000-000000000004', 'parking'),
  ('30000000-0000-0000-0000-000000000004', 'cctv')
ON CONFLICT (property_id, amenity_code) DO NOTHING;

INSERT INTO saved_properties (user_id, property_id)
VALUES
  ('10000000-0000-0000-0000-000000000002', '30000000-0000-0000-0000-000000000002'),
  ('10000000-0000-0000-0000-000000000003', '30000000-0000-0000-0000-000000000001'),
  ('10000000-0000-0000-0000-000000000003', '30000000-0000-0000-0000-000000000003')
ON CONFLICT (user_id, property_id) DO NOTHING;

INSERT INTO booking_enquiries (id, customer_id, room_id, move_in_date, with_food)
VALUES ('80000000-0000-0000-0000-000000000001',
  '10000000-0000-0000-0000-000000000003', '40000000-0000-0000-0000-000000000008', CURRENT_DATE+30, FALSE)
ON CONFLICT (id) DO NOTHING;
