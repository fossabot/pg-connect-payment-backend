package com.pgconnect.payment.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.pgconnect.payment.gateway.RazorpayClient;
import jakarta.validation.constraints.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

@Service
public class MarketplaceService {
    public record BookingInput(@NotNull UUID bedId,boolean withFood,@NotNull @Min(0) Integer pricingVersion,
                               @NotNull LocalDate moveInDate,@NotBlank @Size(max=100) String idempotencyKey) {}
    public record RentInput(@NotNull UUID invoiceId,@NotBlank @Size(max=100) String idempotencyKey) {}
    public record WalkInInput(@NotNull UUID bedId,boolean withFood,@NotNull @Min(0) Integer pricingVersion,
            @NotNull LocalDate moveInDate,@NotBlank @Size(max=150) String residentName,
            @NotBlank @Pattern(regexp="\\+?[0-9]{10,15}") String residentPhone,
            @NotNull @Pattern(regexp="CASH|UPI|BANK") String paymentMethod,
            @NotNull @DecimalMin("0") @Digits(integer=12,fraction=2) BigDecimal amountPaid,
            @NotNull @Size(max=150) String paymentReference,@NotNull UUID registrationId) {}
    public record RefundInput(@NotNull @DecimalMin("0.01") @Digits(integer=12,fraction=2) BigDecimal amount,
                              @NotBlank @Size(max=1000) String reason) {}
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final RazorpayClient gateway;
    private final MarketplacePolicy policy;
    private final OwnerLedger ledger;
    public MarketplaceService(JdbcTemplate jdbc,PlatformTransactionManager manager,RazorpayClient gateway,
                              MarketplacePolicy policy,OwnerLedger ledger) {
        this.jdbc=jdbc; this.tx=new TransactionTemplate(manager); this.gateway=gateway; this.policy=policy; this.ledger=ledger;
    }
    private ResponseStatusException conflict(String message) { return new ResponseStatusException(HttpStatus.CONFLICT,message); }
    private Map<String,Object> one(String sql,Object... args) {
        List<Map<String,Object>> rows=jdbc.queryForList(sql,args);
        if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND,"Record not found");
        return rows.get(0);
    }
    public static void expireHolds(JdbcTemplate jdbc) {
        jdbc.update("UPDATE bookings SET status='CANCELLED',updated_at=now() WHERE status='PAYMENT_PENDING' AND hold_expires_at<=now()");
    }
    private Map<String,Object> price(UUID bed) {
        one("""
                SELECT b.id FROM beds b JOIN rooms r ON r.id=b.room_id JOIN properties p ON p.id=r.property_id
                WHERE b.id=? AND b.active AND r.active AND p.active FOR UPDATE OF b
                """,bed);
        return one("""
                SELECT r.*,p.owner_id FROM beds b JOIN rooms r ON r.id=b.room_id JOIN properties p ON p.id=r.property_id
                WHERE b.id=? FOR SHARE OF r
                """,bed);
    }
    private void validatePrice(Map<String,Object> price,boolean food,int version) {
        if (((Number)price.get("pricing_version")).intValue()!=version) throw new BookingController.PricingChangedConflict();
        if (food && price.get("monthly_rent_with_food")==null)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Food is not available for this room");
    }
    private void available(UUID bed) {
        if (Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM bookings WHERE bed_id=? AND status IN ('APPROVED','PAYMENT_PENDING'))
                """,Boolean.class,bed))) throw conflict("This bed is occupied or temporarily held for checkout");
    }
    private BigDecimal amount(Map<String,Object> map,String key) { return (BigDecimal)map.get(key); }
    private UUID createCheckout(UUID user,UUID booking,UUID invoice,BigDecimal amount,String key) {
        UUID id=UUID.randomUUID();
        jdbc.update("""
                INSERT INTO marketplace_checkouts(id,customer_id,booking_id,invoice_id,amount,idempotency_key) VALUES (?,?,?,?,?,?)
                """,id,user,booking,invoice,amount,key);
        return id;
    }
    public Map<String,Object> startBooking(UUID user,BookingInput body) {
        policy.requireInstant(); gateway.requireEnabled();
        UUID checkout=Objects.requireNonNull(tx.execute(status->{
            expireHolds(jdbc);
            one("SELECT id FROM users WHERE id=? FOR UPDATE",user);
            List<Map<String,Object>> existing=jdbc.queryForList("""
                    SELECT c.id,b.bed_id,b.with_food,b.move_in_date,b.pricing_version FROM marketplace_checkouts c
                    LEFT JOIN bookings b ON b.id=c.booking_id WHERE c.customer_id=? AND c.idempotency_key=?
                    """,user,body.idempotencyKey());
            if (!existing.isEmpty()) {
                Map<String,Object> row=existing.get(0);
                if (!body.bedId().equals(row.get("bed_id")) || !Boolean.valueOf(body.withFood()).equals(row.get("with_food"))
                        || !body.moveInDate().equals(((java.sql.Date)row.get("move_in_date")).toLocalDate())
                        || !body.pricingVersion().equals(row.get("pricing_version")))
                    throw conflict("Checkout key is already used for different booking details");
                return (UUID)row.get("id");
            }
            policy.checkMoveIn(body.moveInDate());
            Map<String,Object> price=price(body.bedId());
            validatePrice(price,body.withFood(),body.pricingVersion());
            if (amount(price,"advance_amount").signum()==0)
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"The owner must configure a positive advance before instant booking");
            if (Boolean.TRUE.equals(jdbc.queryForObject("""
                    SELECT EXISTS(SELECT 1 FROM bookings bk JOIN beds b ON b.id=bk.bed_id JOIN rooms r ON r.id=b.room_id
                    WHERE bk.tenant_user_id=? AND r.property_id=? AND bk.status IN ('PENDING','PAYMENT_PENDING','APPROVED'))
                    """,Boolean.class,user,price.get("property_id"))))
                throw new BookingController.ActiveBookingConflict("You already have an active booking or checkout at this property.");
            if (Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM bookings WHERE tenant_user_id=? AND status='PAYMENT_PENDING')",Boolean.class,user)))
                throw conflict("Finish or cancel your existing checkout before holding another bed");
            available(body.bedId());
            UUID booking=jdbc.queryForObject("""
                    INSERT INTO bookings(tenant_user_id,bed_id,status,booking_source,move_in_date,hold_expires_at,
                      with_food,monthly_rent,advance_amount,refundable_advance,non_refundable_reason,refund_terms,pricing_version)
                    VALUES (?,?,'PAYMENT_PENDING','ONLINE',?,now()+interval '10 minutes',?,?,?,?,?,?,?) RETURNING id
                    """,UUID.class,user,body.bedId(),body.moveInDate(),body.withFood(),
                    price.get(body.withFood() ? "monthly_rent_with_food":"monthly_rent"),price.get("advance_amount"),
                    price.get("refundable_advance"),price.get("non_refundable_reason"),price.get("refund_terms"),body.pricingVersion());
            return createCheckout(user,booking,null,amount(price,"advance_amount"),body.idempotencyKey());
        }));
        ensureOrder(checkout);
        return checkout(user,checkout);
    }
    public Map<String,Object> startRent(UUID user,RentInput body) {
        gateway.requireEnabled();
        UUID checkout=Objects.requireNonNull(tx.execute(status->{
            Map<String,Object> invoice=one("SELECT * FROM rent_invoices WHERE id=? AND tenant_user_id=? FOR UPDATE",body.invoiceId(),user);
            List<Map<String,Object>> existing=jdbc.queryForList("SELECT id,invoice_id FROM marketplace_checkouts WHERE customer_id=? AND idempotency_key=?",user,body.idempotencyKey());
            if (!existing.isEmpty()) {
                if (!body.invoiceId().equals(existing.get(0).get("invoice_id"))) throw conflict("Checkout key is already used");
                return (UUID)existing.get(0).get("id");
            }
            if ("VOID".equals(invoice.get("status")) || amount(invoice,"total_amount").compareTo(amount(invoice,"amount_paid"))<=0)
                throw conflict("Invoice is not payable");
            if (!jdbc.queryForList("SELECT id FROM payment_orders WHERE rent_invoice_id=? AND status IN ('CREATED','ACTIVE')",UUID.class,body.invoiceId()).isEmpty())
                throw conflict("Resume or cancel the existing Stripe payment first");
            List<UUID> active=jdbc.queryForList("SELECT id FROM marketplace_checkouts WHERE invoice_id=? AND status IN ('CREATING','OPEN')",UUID.class,body.invoiceId());
            if (!active.isEmpty()) return active.get(0);
            return createCheckout(user,null,body.invoiceId(),amount(invoice,"total_amount").subtract(amount(invoice,"amount_paid")),body.idempotencyKey());
        }));
        ensureOrder(checkout);
        return checkout(user,checkout);
    }
    private boolean usable(Map<String,Object> checkout) {
        if (!List.of("CREATING","OPEN").contains(checkout.get("status"))) return false;
        if (checkout.get("booking_id")!=null) return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT bk.status='PAYMENT_PENDING' AND bk.hold_expires_at>now() AND b.active AND r.active AND p.active
                FROM bookings bk JOIN beds b ON b.id=bk.bed_id JOIN rooms r ON r.id=b.room_id
                JOIN properties p ON p.id=r.property_id WHERE bk.id=?
                """,Boolean.class,checkout.get("booking_id")));
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT status<>'VOID' AND total_amount-amount_paid>=? FROM rent_invoices WHERE id=?
                """,Boolean.class,checkout.get("amount"),checkout.get("invoice_id")));
    }
    public void ensureOrder(UUID id) {
        tx.executeWithoutResult(status->{
            Map<String,Object> checkout=one("SELECT * FROM marketplace_checkouts WHERE id=? FOR UPDATE",id);
            if (checkout.get("gateway_order_id")!=null) return;
            JsonNode order=gateway.findOrder(id);
            if (order==null && usable(checkout)) order=gateway.createOrder(id,amount(checkout,"amount"));
            if (order==null) { jdbc.update("UPDATE marketplace_checkouts SET status='CANCELLED' WHERE id=?",id); return; }
            if (!id.toString().equals(order.path("receipt").asText()) || !"INR".equals(order.path("currency").asText())
                    || order.path("amount").asLong(-1)!=amount(checkout,"amount").movePointRight(2).longValueExact()
                    || !order.path("id").asText().startsWith("order_")) throw new IllegalStateException("Razorpay order does not match saved checkout");
            jdbc.update("UPDATE marketplace_checkouts SET gateway_order_id=?,status=? WHERE id=?",order.path("id").asText(),usable(checkout) ? "OPEN":"CANCELLED",id);
        });
    }
    public Map<String,Object> checkout(UUID user,UUID id) {
        Map<String,Object> row=one("""
                SELECT c.id,c.status,c.amount,c.gateway_order_id AS "gatewayOrderId",c.booking_id AS "bookingId",
                  c.invoice_id AS "invoiceId",b.status AS "bookingStatus",b.hold_expires_at AS "expiresAt"
                FROM marketplace_checkouts c LEFT JOIN bookings b ON b.id=c.booking_id WHERE c.id=? AND c.customer_id=?
                """,id,user);
        row.put("keyId",gateway.enabled() ? gateway.keyId():"");
        row.put("testMode",true);
        row.put("testCheckoutEnabled",gateway.enabled());
        row.put("refunds",jdbc.queryForList("SELECT id,amount,status,reason FROM marketplace_refunds WHERE checkout_id=? ORDER BY created_at",id));
        return row;
    }
    public void reconcile(UUID id) {
        gateway.requireEnabled();
        ensureOrder(id);
        tx.executeWithoutResult(status->{
            expireHolds(jdbc);
            Map<String,Object> checkout=one("SELECT * FROM marketplace_checkouts WHERE id=? FOR UPDATE",id);
            if (checkout.get("gateway_order_id")==null) return;
            Map<String,Object> target=checkout.get("booking_id")!=null
                    ? one("""
                        SELECT bk.*,p.owner_id FROM bookings bk JOIN beds b ON b.id=bk.bed_id
                        JOIN rooms r ON r.id=b.room_id JOIN properties p ON p.id=r.property_id WHERE bk.id=? FOR UPDATE OF bk
                        """,checkout.get("booking_id"))
                    : one("SELECT * FROM rent_invoices WHERE id=? FOR UPDATE",checkout.get("invoice_id"));
            for (JsonNode payment:gateway.payments(checkout.get("gateway_order_id").toString())) {
                if (!List.of("authorized","captured").contains(payment.path("status").asText())) continue;
                validatePayment(checkout,payment);
                if (checkout.get("gateway_payment_id")==null && payment.path("amount_refunded").asLong(0)>0)
                    throw new IllegalStateException("Payment was externally refunded; manual reconciliation is required");
                if ("authorized".equals(payment.path("status").asText())) {
                    if (!usable(checkout)) continue;
                    String authorizedId=payment.path("id").asText();
                    payment=gateway.capture(payment.path("id").asText(),amount(checkout,"amount"));
                    validatePayment(checkout,payment);
                    if (!authorizedId.equals(payment.path("id").asText())) throw new IllegalStateException("Captured payment identifier changed");
                    if (!"captured".equals(payment.path("status").asText())) continue;
                }
                String paymentId=payment.path("id").asText();
                if (checkout.get("gateway_payment_id")!=null) {
                    if (!paymentId.equals(checkout.get("gateway_payment_id"))) throw new IllegalStateException("Multiple captured payments require reconciliation");
                    continue;
                }
                BigDecimal paid=amount(checkout,"amount");
                boolean allocated=usable(checkout);
                jdbc.update("UPDATE marketplace_checkouts SET status='PAID',gateway_payment_id=? WHERE id=?",paymentId,id);
                UUID owner=(UUID)target.get("owner_id"),booking=(UUID)checkout.get("booking_id");
                if (allocated && booking!=null) {
                    jdbc.update("UPDATE bookings SET status='APPROVED',updated_at=now() WHERE id=?",booking);
                    jdbc.update("UPDATE bookings SET status='REJECTED',updated_at=now() WHERE bed_id=? AND status='PENDING'",target.get("bed_id"));
                    ledger.advance(owner,booking,id,paid);
                } else if (allocated) {
                    jdbc.update("""
                            UPDATE rent_invoices SET amount_paid=amount_paid+?,
                              status=CASE WHEN amount_paid+?=total_amount THEN 'PAID' ELSE 'PARTIALLY_PAID' END,updated_at=now() WHERE id=?
                            """,paid,paid,checkout.get("invoice_id"));
                    ledger.rent(owner,paymentId,paid);
                } else {
                    if (booking!=null) jdbc.update("UPDATE bookings SET status='CANCELLED',updated_at=now() WHERE id=? AND status='PAYMENT_PENDING'",booking);
                    saveRefund(id,new RefundInput(paid,"Payment arrived after checkout became unavailable"),false);
                }
                checkout.put("gateway_payment_id",paymentId);
            }
            if (checkout.get("gateway_payment_id")==null && !usable(checkout))
                jdbc.update("UPDATE marketplace_checkouts SET status='CANCELLED' WHERE id=?",id);
            jdbc.update("UPDATE marketplace_checkouts SET last_reconciled_at=now() WHERE id=?",id);
        });
        for (UUID refund:jdbc.queryForList("SELECT id FROM marketplace_refunds WHERE checkout_id=? AND status='PENDING'",UUID.class,id)) processRefund(refund);
    }
    private void validatePayment(Map<String,Object> checkout,JsonNode payment) {
        if (!checkout.get("gateway_order_id").equals(payment.path("order_id").asText())
                || !"INR".equals(payment.path("currency").asText())
                || payment.path("amount").asLong(-1)!=amount(checkout,"amount").movePointRight(2).longValueExact()
                || !payment.path("id").asText().startsWith("pay_")) throw new IllegalStateException("Razorpay payment does not match checkout");
    }
    public Map<String,Object> walkIn(UUID owner,WalkInInput body) {
        policy.requireInstant();
        return Objects.requireNonNull(tx.execute(status->{
            expireHolds(jdbc);
            List<Map<String,Object>> previous=jdbc.queryForList("""
                    SELECT bk.* FROM bookings bk JOIN beds b ON b.id=bk.bed_id
                    JOIN rooms r ON r.id=b.room_id JOIN properties p ON p.id=r.property_id WHERE bk.id=? AND p.owner_id=?
                    """,body.registrationId(),owner);
            if (!previous.isEmpty()) {
                Map<String,Object> row=previous.get(0);
                if (!"WALK_IN".equals(row.get("booking_source")) || !body.bedId().equals(row.get("bed_id"))
                        || !body.residentPhone().equals(row.get("resident_phone")) || !body.residentName().trim().equals(row.get("resident_name"))
                        || !body.paymentMethod().equals(row.get("offline_payment_method"))
                        || body.amountPaid().compareTo(amount(row,"offline_amount_paid"))!=0
                        || !body.paymentReference().trim().equals(row.get("offline_payment_reference"))
                        || !Boolean.valueOf(body.withFood()).equals(row.get("with_food"))
                        || !body.pricingVersion().equals(row.get("pricing_version"))
                        || !body.moveInDate().equals(((java.sql.Date)row.get("move_in_date")).toLocalDate()))
                    throw conflict("Registration ID is already used");
                return previous.get(0);
            }
            policy.checkMoveIn(body.moveInDate());
            Map<String,Object> price=price(body.bedId());
            if (!owner.equals(price.get("owner_id"))) throw new ResponseStatusException(HttpStatus.NOT_FOUND,"Owner bed not found");
            validatePrice(price,body.withFood(),body.pricingVersion()); available(body.bedId());
            if (body.amountPaid().compareTo(amount(price,"advance_amount"))>0)
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Record only the advance collected; rent is accounted separately");
            if (!"CASH".equals(body.paymentMethod()) && body.amountPaid().signum()>0 && body.paymentReference().isBlank())
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Enter the UPI or bank reference");
            return jdbc.queryForMap("""
                    INSERT INTO bookings(id,bed_id,status,booking_source,move_in_date,with_food,monthly_rent,advance_amount,
                      refundable_advance,non_refundable_reason,refund_terms,pricing_version,resident_name,resident_phone,
                      offline_payment_method,offline_amount_paid,offline_payment_reference)
                    VALUES (?,?,'APPROVED','WALK_IN',?,?,?,?,?,?,?,?,?,?,?,?,?) RETURNING id,status
                    """,body.registrationId(),body.bedId(),body.moveInDate(),body.withFood(),
                    price.get(body.withFood() ? "monthly_rent_with_food":"monthly_rent"),price.get("advance_amount"),price.get("refundable_advance"),
                    price.get("non_refundable_reason"),price.get("refund_terms"),body.pricingVersion(),body.residentName().trim(),
                    body.residentPhone(),body.paymentMethod(),body.amountPaid(),body.paymentReference().trim());
        }));
    }
    public void checkIn(UUID owner,UUID booking) {
        tx.executeWithoutResult(status->{
            Map<String,Object> row=one("""
                    SELECT bk.* FROM bookings bk JOIN beds b ON b.id=bk.bed_id JOIN rooms r ON r.id=b.room_id
                    JOIN properties p ON p.id=r.property_id WHERE bk.id=? AND p.owner_id=? FOR UPDATE OF bk
                    """,booking,owner);
            if (!"APPROVED".equals(row.get("status")) || row.get("move_in_date")==null
                    || ((java.sql.Date)row.get("move_in_date")).toLocalDate().isAfter(LocalDate.now(MarketplacePolicy.ZONE)))
                throw conflict("Check-in requires a confirmed booking and its move-in date");
            jdbc.update("UPDATE bookings SET checked_in_at=COALESCE(checked_in_at,now()),updated_at=now() WHERE id=?",booking);
            one("SELECT id FROM owner_profiles WHERE id=? FOR UPDATE",owner);
            jdbc.update("""
                    UPDATE owner_ledger SET eligible_at=COALESCE(eligible_at,now()) WHERE booking_id=?
                    AND kind IN ('ADVANCE_RECEIVED','ADVANCE_HOLD_OFFSET','ADVANCE_HOLD_OFFSET_REVERSAL')
                    """,booking);
        });
    }
    private UUID saveRefund(UUID checkout,RefundInput body,boolean ownerDebit) {
        Map<String,Object> row=one("SELECT * FROM marketplace_checkouts WHERE id=? FOR UPDATE",checkout);
        if (!"PAID".equals(row.get("status"))) throw conflict("Only a captured payment can be refunded");
        List<UUID> pending=jdbc.queryForList("SELECT id FROM marketplace_refunds WHERE checkout_id=? AND status='PENDING'",UUID.class,checkout);
        if (!pending.isEmpty()) throw conflict("A refund is already pending; wait for reconciliation");
        BigDecimal used=jdbc.queryForObject("SELECT COALESCE(sum(amount),0) FROM marketplace_refunds WHERE checkout_id=? AND status<>'FAILED'",BigDecimal.class,checkout);
        if (body.amount().compareTo(amount(row,"amount").subtract(Objects.requireNonNull(used)))>0) throw conflict("Refund exceeds remaining paid amount");
        UUID id=UUID.randomUUID();
        BigDecimal commission=ownerDebit && row.get("invoice_id")!=null
                ? used.add(body.amount()).multiply(MarketplacePolicy.COMMISSION).setScale(2,java.math.RoundingMode.HALF_UP)
                    .subtract(used.multiply(MarketplacePolicy.COMMISSION).setScale(2,java.math.RoundingMode.HALF_UP))
                : BigDecimal.ZERO;
        jdbc.update("INSERT INTO marketplace_refunds(id,checkout_id,amount,reason,owner_debit,commission_return) VALUES (?,?,?,?,?,?)",id,checkout,body.amount(),body.reason(),ownerDebit,commission);
        if (ownerDebit) {
            UUID owner=ownerFor(row);
            ledger.refund(owner,(UUID)row.get("booking_id"),id,body.amount());
            if (row.get("invoice_id")!=null)
                ledger.entry(owner,null,"refund-commission:"+id,"RENT_COMMISSION_RETURN",commission,true);
        }
        return id;
    }
    private boolean creditedToOwner(UUID checkout) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM marketplace_checkouts c JOIN owner_ledger l
                ON l.event_key='advance:'||c.id::text OR l.event_key='rent:'||c.gateway_payment_id WHERE c.id=?)
                """,Boolean.class,checkout));
    }
    private UUID ownerFor(Map<String,Object> checkout) {
        if (checkout.get("booking_id")!=null) return jdbc.queryForObject("""
                SELECT p.owner_id FROM bookings bk JOIN beds b ON b.id=bk.bed_id JOIN rooms r ON r.id=b.room_id
                JOIN properties p ON p.id=r.property_id WHERE bk.id=?
                """,UUID.class,checkout.get("booking_id"));
        return jdbc.queryForObject("SELECT owner_id FROM rent_invoices WHERE id=?",UUID.class,checkout.get("invoice_id"));
    }
    public Map<String,Object> ownerCheckout(UUID owner,UUID id) {
        Map<String,Object> row=one("SELECT * FROM marketplace_checkouts WHERE id=?",id);
        if (!owner.equals(ownerFor(row))) throw new ResponseStatusException(HttpStatus.NOT_FOUND,"Owner payment not found");
        return checkout((UUID)row.get("customer_id"),id);
    }
    public void cancel(UUID user,UUID checkout) {
        gateway.requireEnabled();
        UUID refund=tx.execute(status->{
            Map<String,Object> row=one("SELECT * FROM marketplace_checkouts WHERE id=? AND customer_id=? FOR UPDATE",checkout,user);
            if (row.get("booking_id")==null) {
                if ("PAID".equals(row.get("status"))) throw conflict("Ask the owner to refund a paid rent invoice");
                jdbc.update("UPDATE marketplace_checkouts SET status='CANCELLED' WHERE id=?",checkout);
                return null;
            }
            Map<String,Object> booking=one("SELECT * FROM bookings WHERE id=? FOR UPDATE",row.get("booking_id"));
            if (booking.get("checked_in_at")!=null) throw conflict("Ask the owner to return the refundable advance under your agreed terms");
            jdbc.update("UPDATE bookings SET status='CANCELLED',updated_at=now() WHERE id=? AND status IN ('PAYMENT_PENDING','APPROVED')",row.get("booking_id"));
            if ("PAID".equals(row.get("status"))) {
                List<UUID> pending=jdbc.queryForList("SELECT id FROM marketplace_refunds WHERE checkout_id=? AND status='PENDING'",UUID.class,checkout);
                if (!pending.isEmpty()) return pending.get(0);
                BigDecimal refunded=Objects.requireNonNull(jdbc.queryForObject(
                        "SELECT COALESCE(sum(amount),0) FROM marketplace_refunds WHERE checkout_id=? AND status='PROCESSED'",BigDecimal.class,checkout));
                if (refunded.compareTo(amount(row,"amount"))==0) return null;
                return saveRefund(checkout,new RefundInput(amount(row,"amount").subtract(refunded),"Customer cancellation before check-in"),creditedToOwner(checkout));
            }
            jdbc.update("UPDATE marketplace_checkouts SET status='CANCELLED' WHERE id=?",checkout);
            return null;
        });
        if (refund!=null) processRefund(refund);
        else reconcile(checkout);
    }
    public void ownerRefund(UUID owner,UUID checkout,RefundInput body) {
        gateway.requireEnabled();
        UUID refund=Objects.requireNonNull(tx.execute(status->{
            Map<String,Object> row=one("SELECT * FROM marketplace_checkouts WHERE id=? FOR UPDATE",checkout);
            if (!owner.equals(ownerFor(row))) throw new ResponseStatusException(HttpStatus.NOT_FOUND,"Owner payment not found");
            return saveRefund(checkout,body,creditedToOwner(checkout));
        }));
        processRefund(refund);
    }
    public void processRefund(UUID id) {
        tx.executeWithoutResult(status->{
            Map<String,Object> refund=one("SELECT * FROM marketplace_refunds WHERE id=? FOR UPDATE",id);
            if (!"PENDING".equals(refund.get("status"))) return;
            Map<String,Object> checkout=one("SELECT * FROM marketplace_checkouts WHERE id=?",refund.get("checkout_id"));
            JsonNode result=refund.get("gateway_refund_id")==null
                    ? gateway.refund(checkout.get("gateway_payment_id").toString(),id,amount(refund,"amount"))
                    : gateway.fetchRefund(refund.get("gateway_refund_id").toString());
            if (!checkout.get("gateway_payment_id").equals(result.path("payment_id").asText())
                    || result.path("amount").asLong(-1)!=amount(refund,"amount").movePointRight(2).longValueExact()
                    || !result.path("id").asText().startsWith("rfnd_")
                    || !List.of("pending","processed","failed").contains(result.path("status").asText()))
                throw new IllegalStateException("Razorpay refund does not match saved request");
            String state=result.path("status").asText().toUpperCase(java.util.Locale.ROOT);
            jdbc.update("UPDATE marketplace_refunds SET gateway_refund_id=?,status=? WHERE id=?",result.path("id").asText(),state,id);
            if ("FAILED".equals(state) && Boolean.TRUE.equals(refund.get("owner_debit"))) {
                UUID owner=ownerFor(checkout);
                ledger.refundFailed(owner,(UUID)checkout.get("booking_id"),id,amount(refund,"amount"));
                if (checkout.get("invoice_id")!=null)
                    ledger.entry(owner,null,"refund-commission-failed:"+id,"COMMISSION_RETURN_REVERSAL",
                            amount(refund,"commission_return").negate(),true);
            }
        });
    }
}
