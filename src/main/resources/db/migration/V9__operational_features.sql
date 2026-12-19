ALTER TABLE users ADD COLUMN deleted_at TIMESTAMPTZ;

CREATE TABLE notifications (
  id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  user_id UUID NOT NULL REFERENCES users(id),
  event_key VARCHAR(200) NOT NULL,
  kind VARCHAR(30) NOT NULL,
  title VARCHAR(150) NOT NULL,
  body VARCHAR(1000) NOT NULL,
  resource_id UUID,
  read_at TIMESTAMPTZ,
  created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  UNIQUE(user_id,event_key)
);
CREATE INDEX idx_notifications_inbox ON notifications(user_id,created_at DESC);
CREATE TABLE push_devices (
  id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  user_id UUID NOT NULL REFERENCES users(id),
  token VARCHAR(4096) NOT NULL UNIQUE,
  updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE TABLE push_deliveries (
  notification_id UUID NOT NULL REFERENCES notifications(id) ON DELETE CASCADE,
  device_id UUID NOT NULL REFERENCES push_devices(id) ON DELETE CASCADE,
  status VARCHAR(20) NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING','SENT','FAILED')),
  attempts INTEGER NOT NULL DEFAULT 0,
  next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  error_code VARCHAR(100),
  PRIMARY KEY(notification_id,device_id)
);

CREATE TABLE support_tickets (
  id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  user_id UUID NOT NULL REFERENCES users(id),
  subject VARCHAR(150) NOT NULL,
  category VARCHAR(30) NOT NULL CHECK (category IN ('BOOKING','PAYMENT','REFUND','ACCOUNT','OTHER')),
  status VARCHAR(20) NOT NULL DEFAULT 'OPEN' CHECK (status IN ('OPEN','IN_PROGRESS','RESOLVED')),
  created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE TABLE support_messages (
  id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  ticket_id UUID NOT NULL REFERENCES support_tickets(id),
  author_id UUID NOT NULL REFERENCES users(id),
  from_admin BOOLEAN NOT NULL,
  body VARCHAR(3000) NOT NULL,
  created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_support_ticket_user ON support_tickets(user_id,created_at DESC);
CREATE TABLE account_deletion_requests (
  id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  user_id UUID NOT NULL REFERENCES users(id),
  status VARCHAR(20) NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING','APPROVED','REJECTED')),
  reason VARCHAR(1000) NOT NULL,
  review_note VARCHAR(1000),
  reviewed_by UUID REFERENCES users(id),
  created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  reviewed_at TIMESTAMPTZ
);
CREATE UNIQUE INDEX idx_deletion_pending ON account_deletion_requests(user_id) WHERE status='PENDING';
CREATE TABLE admin_audit (
  id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  admin_id UUID NOT NULL REFERENCES users(id),
  action VARCHAR(50) NOT NULL,
  resource_id UUID NOT NULL,
  note VARCHAR(1000) NOT NULL,
  created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE FUNCTION notify_booking_change() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE owner_user UUID;
BEGIN
  IF TG_OP='UPDATE' AND NEW.status=OLD.status THEN RETURN NEW; END IF;
  SELECT o.user_id INTO owner_user FROM beds b JOIN rooms r ON r.id=b.room_id
    JOIN properties p ON p.id=r.property_id JOIN owner_profiles o ON o.id=p.owner_id WHERE b.id=NEW.bed_id;
  INSERT INTO notifications(user_id,event_key,kind,title,body,resource_id)
    SELECT recipient, 'booking:'||NEW.id||':'||NEW.status, 'BOOKING','Booking update',
      'Booking status: '||CASE WHEN NEW.status='APPROVED' THEN 'CONFIRMED' ELSE NEW.status END||'. Open Bookings for details.',NEW.id
    FROM (SELECT NEW.tenant_user_id AS recipient UNION SELECT owner_user) recipients
    JOIN users u ON u.id=recipient AND u.deleted_at IS NULL
    ON CONFLICT(user_id,event_key) DO NOTHING;
  RETURN NEW;
END $$;
CREATE TRIGGER booking_notifications AFTER INSERT OR UPDATE OF status ON bookings
  FOR EACH ROW EXECUTE FUNCTION notify_booking_change();

CREATE FUNCTION notify_marketplace_change() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE customer UUID; owner_user UUID; checkout UUID; label TEXT; key TEXT;
BEGIN
  IF TG_OP='UPDATE' AND NEW.status=OLD.status THEN RETURN NEW; END IF;
  IF TG_TABLE_NAME='marketplace_checkouts' THEN
    IF NEW.status<>'PAID' OR NEW.gateway_payment_id IS NULL THEN RETURN NEW; END IF;
    checkout:=NEW.id; label:='Payment verified (test mode).'; key:='payment:'||NEW.id;
  ELSE
    checkout:=NEW.checkout_id; label:='Refund status: '||NEW.status||' (test mode).';
    key:='refund:'||NEW.id||':'||NEW.status;
  END IF;
  SELECT c.customer_id, o.user_id INTO customer,owner_user FROM marketplace_checkouts c
    LEFT JOIN bookings bk ON bk.id=c.booking_id LEFT JOIN beds b ON b.id=bk.bed_id
    LEFT JOIN rooms r ON r.id=b.room_id LEFT JOIN properties p ON p.id=r.property_id
    LEFT JOIN rent_invoices i ON i.id=c.invoice_id
    JOIN owner_profiles o ON o.id=COALESCE(p.owner_id,i.owner_id) WHERE c.id=checkout;
  INSERT INTO notifications(user_id,event_key,kind,title,body,resource_id)
    SELECT recipient,key,CASE WHEN TG_TABLE_NAME='marketplace_checkouts' THEN 'PAYMENT' ELSE 'REFUND' END,
      CASE WHEN TG_TABLE_NAME='marketplace_checkouts' THEN 'Payment update' ELSE 'Refund update' END,
      label||' Open Payments and receipts for details.',checkout
    FROM (SELECT customer AS recipient UNION SELECT owner_user) recipients
    JOIN users u ON u.id=recipient AND u.deleted_at IS NULL ON CONFLICT(user_id,event_key) DO NOTHING;
  RETURN NEW;
END $$;
CREATE TRIGGER checkout_notifications AFTER INSERT OR UPDATE OF status ON marketplace_checkouts
  FOR EACH ROW EXECUTE FUNCTION notify_marketplace_change();
CREATE TRIGGER refund_notifications AFTER INSERT OR UPDATE OF status ON marketplace_refunds
  FOR EACH ROW EXECUTE FUNCTION notify_marketplace_change();

CREATE FUNCTION notify_stripe_payment() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  IF NEW.status='SUCCESS' THEN
    INSERT INTO notifications(user_id,event_key,kind,title,body,resource_id)
      SELECT recipient,'stripe:'||NEW.id,'PAYMENT','Payment verified',
        'Rent payment verified (test mode). Open Payments and receipts for details.',NEW.id
      FROM payment_orders po JOIN owner_profiles o ON o.id=po.owner_id
      CROSS JOIN LATERAL (SELECT po.payer_user_id AS recipient UNION SELECT o.user_id) recipients
      JOIN users u ON u.id=recipient AND u.deleted_at IS NULL
      WHERE po.id=NEW.payment_order_id AND po.gateway='STRIPE'
      ON CONFLICT(user_id,event_key) DO NOTHING;
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER stripe_notifications AFTER INSERT ON payment_transactions
  FOR EACH ROW EXECUTE FUNCTION notify_stripe_payment();

-- Serialize new financial obligations with deletion approval's user lock.
CREATE FUNCTION require_active_account() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE customer UUID; owner_user UUID; removed TIMESTAMPTZ;
BEGIN
  IF TG_TABLE_NAME='bookings' THEN
    customer:=NEW.tenant_user_id;
    SELECT o.user_id INTO owner_user FROM beds b JOIN rooms r ON r.id=b.room_id
      JOIN properties p ON p.id=r.property_id JOIN owner_profiles o ON o.id=p.owner_id WHERE b.id=NEW.bed_id;
  ELSIF TG_TABLE_NAME='rent_invoices' THEN
    customer:=NEW.tenant_user_id;
    SELECT user_id INTO owner_user FROM owner_profiles WHERE id=NEW.owner_id;
  ELSIF TG_TABLE_NAME='marketplace_checkouts' THEN
    customer:=NEW.customer_id;
  ELSIF TG_TABLE_NAME='payment_orders' THEN
    customer:=NEW.payer_user_id;
    SELECT user_id INTO owner_user FROM owner_profiles WHERE id=NEW.owner_id;
  ELSE
    SELECT user_id INTO owner_user FROM owner_profiles WHERE id=NEW.owner_id;
  END IF;
  FOR removed IN SELECT deleted_at FROM users WHERE id IN (customer,owner_user) ORDER BY id FOR UPDATE LOOP
    IF removed IS NOT NULL THEN RAISE EXCEPTION 'Account deleted' USING ERRCODE='23514'; END IF;
  END LOOP;
  RETURN NEW;
END $$;
CREATE TRIGGER active_booking_account BEFORE INSERT ON bookings FOR EACH ROW EXECUTE FUNCTION require_active_account();
CREATE TRIGGER active_invoice_account BEFORE INSERT ON rent_invoices FOR EACH ROW EXECUTE FUNCTION require_active_account();
CREATE TRIGGER active_checkout_account BEFORE INSERT ON marketplace_checkouts FOR EACH ROW EXECUTE FUNCTION require_active_account();
CREATE TRIGGER active_payment_account BEFORE INSERT ON payment_orders FOR EACH ROW EXECUTE FUNCTION require_active_account();
CREATE TRIGGER active_ledger_account BEFORE INSERT ON owner_ledger FOR EACH ROW EXECUTE FUNCTION require_active_account();
