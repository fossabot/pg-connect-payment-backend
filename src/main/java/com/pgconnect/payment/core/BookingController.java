package com.pgconnect.payment.core;

import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Min;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.math.BigDecimal;

@RestController
@RequestMapping("/api/v1")
@SecurityRequirement(name="bearerAuth")
public class BookingController {
    private final JdbcTemplate jdbc;
    private final Access access;
    private final MarketplacePolicy policy;
    public BookingController(JdbcTemplate jdbc,Access access,MarketplacePolicy policy) { this.jdbc=jdbc; this.access=access; this.policy=policy; }
    public record BookingRequest(@NotNull UUID bedId, boolean withFood, @Min(0) Integer pricingVersion) {
        public BookingRequest(UUID bedId) { this(bedId,false,null); }
    }
    private record BedTarget(UUID bedId, UUID propertyId) {}
    private record BookingPrice(BigDecimal rent, BigDecimal food, BigDecimal advance, BigDecimal refundable,
                                String reason, String terms, int version) {}
    private record ApprovalTarget(UUID bedId, UUID propertyId, UUID tenantId) {}
    static class ActiveBookingConflict extends RuntimeException {
        ActiveBookingConflict(String message) { super(message); }
    }
    static class PricingChangedConflict extends RuntimeException {
        PricingChangedConflict() { super("Pricing changed. Review the refreshed property details before requesting again."); }
    }

    private void lockCustomer(UUID user) {
        jdbc.queryForObject("SELECT id FROM users WHERE id=? FOR UPDATE",UUID.class,user);
    }

    private boolean hasOtherActiveBooking(UUID user,UUID propertyId,UUID excludedBooking) {
        String exclude = excludedBooking == null ? "" : " AND bk.id<>?";
        String sql="""
                SELECT EXISTS(SELECT 1 FROM bookings bk JOIN beds b ON b.id=bk.bed_id
                  JOIN rooms r ON r.id=b.room_id
                  WHERE bk.tenant_user_id=? AND r.property_id=? AND bk.status IN ('PENDING','PAYMENT_PENDING','APPROVED')
                """+exclude+")";
        return Boolean.TRUE.equals(excludedBooking == null
                ? jdbc.queryForObject(sql,Boolean.class,user,propertyId)
                : jdbc.queryForObject(sql,Boolean.class,user,propertyId,excludedBooking));
    }

    @PostMapping("/customer/bookings")
    @Transactional
    public Map<String,Object> request(@AuthenticationPrincipal UUID user,@Valid @RequestBody BookingRequest body) {
        if (policy.instantEnabled()) throw new ResponseStatusException(HttpStatus.CONFLICT,"Use the instant booking checkout; existing requests keep their approval flow");
        MarketplaceService.expireHolds(jdbc);
        lockCustomer(user);
        List<BedTarget> beds=jdbc.query("""
                SELECT b.id,r.property_id FROM beds b JOIN rooms r ON r.id=b.room_id JOIN properties p ON p.id=r.property_id
                WHERE b.id=? AND b.active AND r.active AND p.active FOR UPDATE OF b
                """,(rs,row)->new BedTarget(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class)),body.bedId());
        if (beds.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND,"Available bed not found");
        BookingPrice price=jdbc.queryForObject("""
                SELECT r.monthly_rent,r.monthly_rent_with_food,r.advance_amount,r.refundable_advance,
                  r.non_refundable_reason,r.refund_terms,r.pricing_version
                FROM rooms r JOIN beds b ON b.room_id=r.id WHERE b.id=? FOR SHARE OF r
                """,(rs,row)->new BookingPrice(rs.getBigDecimal(1),rs.getBigDecimal(2),rs.getBigDecimal(3),
                rs.getBigDecimal(4),rs.getString(5),rs.getString(6),rs.getInt(7)),body.bedId());
        if (price == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND,"Room pricing not found");
        if (body.pricingVersion() == null && (price.food() != null || price.advance().signum() > 0))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Review and confirm the room pricing before requesting");
        if (body.pricingVersion() != null && body.pricingVersion() != price.version())
            throw new PricingChangedConflict();
        if (body.withFood() && price.food() == null)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Food is not available for this room");
        if (hasOtherActiveBooking(user,beds.get(0).propertyId(),null))
            throw new ActiveBookingConflict("You already have an active request or booking at this property.");
        Integer occupied=jdbc.queryForObject("SELECT count(*) FROM bookings WHERE bed_id=? AND status IN ('APPROVED','PAYMENT_PENDING')",Integer.class,body.bedId());
        if (occupied != null && occupied > 0) throw new ResponseStatusException(HttpStatus.CONFLICT,"Bed is occupied");
        return jdbc.queryForMap("""
                INSERT INTO bookings(tenant_user_id,bed_id,with_food,monthly_rent,advance_amount,refundable_advance,
                  non_refundable_reason,refund_terms,pricing_version) VALUES (?,?,?,?,?,?,?,?,?) RETURNING id,status
                """,user,body.bedId(),body.withFood(),body.withFood() ? price.food() : price.rent(),
                price.advance(),price.refundable(),price.reason(),price.terms(),price.version());
    }
    @GetMapping("/customer/bookings")
    public List<Map<String,Object>> customer(@AuthenticationPrincipal UUID user) {
        return jdbc.queryForList("""
                SELECT bk.id,bk.status,bk.created_at AS "createdAt",p.id AS "propertyId",p.name AS "propertyName",
                  r.name AS "roomName",b.label AS "bedLabel",bk.with_food AS "withFood",
                  bk.monthly_rent AS "monthlyRent",bk.advance_amount AS "advanceAmount",
                  bk.refundable_advance AS "refundableAdvance",bk.advance_amount-bk.refundable_advance AS "nonRefundableAdvance",
                  bk.non_refundable_reason AS "nonRefundableReason",bk.refund_terms AS "refundTerms",
                  bk.booking_source AS "bookingSource",bk.move_in_date AS "moveInDate",bk.checked_in_at AS "checkedInAt",
                  bk.hold_expires_at AS "holdExpiresAt",(SELECT id FROM marketplace_checkouts WHERE booking_id=bk.id) AS "checkoutId"
                FROM bookings bk JOIN beds b ON b.id=bk.bed_id JOIN rooms r ON r.id=b.room_id
                JOIN properties p ON p.id=r.property_id WHERE bk.tenant_user_id=? ORDER BY bk.created_at DESC LIMIT 100
                """,user);
    }
    @PostMapping("/customer/bookings/{id}/cancel")
    public void cancel(@AuthenticationPrincipal UUID user,@PathVariable UUID id) {
        Access.found(jdbc.update("UPDATE bookings SET status='CANCELLED',updated_at=now() WHERE id=? AND tenant_user_id=? AND status='PENDING'",id,user));
    }
    @GetMapping("/owner/bookings")
    public List<Map<String,Object>> owner(@AuthenticationPrincipal UUID user) {
        return jdbc.queryForList("""
                SELECT bk.id,bk.status,bk.created_at AS "createdAt",u.id AS "tenantId",
                  COALESCE(u.full_name,bk.resident_name) AS "tenantName",COALESCE(u.phone_number,bk.resident_phone) AS "tenantPhone",
                  p.id AS "propertyId",p.name AS "propertyName",r.name AS "roomName",b.label AS "bedLabel",
                  bk.with_food AS "withFood",bk.monthly_rent AS "monthlyRent",bk.advance_amount AS "advanceAmount",
                  bk.refundable_advance AS "refundableAdvance",bk.advance_amount-bk.refundable_advance AS "nonRefundableAdvance",
                  bk.non_refundable_reason AS "nonRefundableReason",bk.refund_terms AS "refundTerms",
                  bk.booking_source AS "bookingSource",bk.move_in_date AS "moveInDate",bk.checked_in_at AS "checkedInAt",
                  bk.offline_payment_method AS "offlinePaymentMethod",bk.offline_amount_paid AS "offlineAmountPaid",
                  bk.offline_payment_reference AS "offlinePaymentReference",(SELECT id FROM marketplace_checkouts WHERE booking_id=bk.id) AS "checkoutId"
                FROM bookings bk LEFT JOIN users u ON u.id=bk.tenant_user_id JOIN beds b ON b.id=bk.bed_id
                JOIN rooms r ON r.id=b.room_id JOIN properties p ON p.id=r.property_id
                WHERE p.owner_id=? ORDER BY bk.created_at DESC LIMIT 100
                """,access.owner(user));
    }
    @PostMapping("/owner/bookings/{id}/approve")
    @Transactional
    public void approve(@AuthenticationPrincipal UUID user,@PathVariable UUID id) {
        MarketplaceService.expireHolds(jdbc);
        List<ApprovalTarget> targets=jdbc.query("""
                SELECT b.id,r.property_id,bk.tenant_user_id FROM bookings bk JOIN beds b ON b.id=bk.bed_id
                JOIN rooms r ON r.id=b.room_id JOIN properties p ON p.id=r.property_id
                WHERE bk.id=? AND p.owner_id=? AND b.active AND r.active AND p.active AND bk.status='PENDING'
                """,(rs,row)->new ApprovalTarget(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),
                rs.getObject(3,UUID.class)),id,access.owner(user));
        if (targets.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND,"Booking or active bed not found");
        ApprovalTarget target=targets.get(0);
        lockCustomer(target.tenantId());
        List<UUID> beds=jdbc.query("""
                SELECT b.id FROM bookings bk JOIN beds b ON b.id=bk.bed_id JOIN rooms r ON r.id=b.room_id
                JOIN properties p ON p.id=r.property_id
                WHERE bk.id=? AND p.owner_id=? AND b.active AND r.active AND p.active FOR UPDATE OF b
                """,(rs,row)->rs.getObject(1,UUID.class),id,access.owner(user));
        if (beds.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND,"Booking or active bed not found");
        if (hasOtherActiveBooking(target.tenantId(),target.propertyId(),id))
            throw new ActiveBookingConflict("This customer has another active request or booking at this property.");
        Integer occupied=jdbc.queryForObject("SELECT count(*) FROM bookings WHERE bed_id=? AND status IN ('APPROVED','PAYMENT_PENDING')",Integer.class,beds.get(0));
        if (occupied != null && occupied > 0) throw new ResponseStatusException(HttpStatus.CONFLICT,"Bed is occupied");
        Access.found(jdbc.update("UPDATE bookings SET status='APPROVED',updated_at=now() WHERE id=? AND status='PENDING'",id));
        jdbc.update("UPDATE bookings SET status='REJECTED',updated_at=now() WHERE bed_id=? AND status='PENDING'",beds.get(0));
    }
    @PostMapping("/owner/bookings/{id}/reject")
    public void reject(@AuthenticationPrincipal UUID user,@PathVariable UUID id) { transition(user,id,"PENDING","REJECTED"); }
    @PostMapping("/owner/bookings/{id}/complete")
    public void complete(@AuthenticationPrincipal UUID user,@PathVariable UUID id) { transition(user,id,"APPROVED","COMPLETED"); }
    private void transition(UUID user,UUID id,String from,String to) {
        Access.found(jdbc.update("""
                UPDATE bookings bk SET status=?,updated_at=now() FROM beds b JOIN rooms r ON r.id=b.room_id
                JOIN properties p ON p.id=r.property_id WHERE bk.id=? AND bk.bed_id=b.id AND p.owner_id=? AND bk.status=?
                  AND (bk.booking_source<>'ONLINE' OR bk.checked_in_at IS NOT NULL OR ?<>'COMPLETED')
                """,to,id,access.owner(user),from,to));
    }
}
