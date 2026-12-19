package com.pgconnect.payment.core;

import com.pgconnect.payment.gateway.RazorpayClient;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1")
public class MarketplaceController {
    private final MarketplaceService service;
    private final JdbcTemplate jdbc;
    private final Access access;
    private final MarketplacePolicy policy;
    private final RazorpayClient gateway;
    private final OwnerLedger ledger;
    public MarketplaceController(MarketplaceService service,JdbcTemplate jdbc,Access access,MarketplacePolicy policy,
                                 RazorpayClient gateway,OwnerLedger ledger) {
        this.service=service; this.jdbc=jdbc; this.access=access; this.policy=policy; this.gateway=gateway; this.ledger=ledger;
    }
    @GetMapping("/booking-settings")
    public Map<String,Object> settings() {
        return Map.of("instantEnabled",policy.instantEnabled(),"testCheckoutEnabled",gateway.enabled(),"testMode",true,
                "commissionPercent",5,"ownerReserve",1000,"holdMinutes",10,"instantMoveInDays",7);
    }
    @PostMapping("/customer/booking-checkouts")
    public Map<String,Object> book(@AuthenticationPrincipal UUID user,@Valid @RequestBody MarketplaceService.BookingInput body) {
        return service.startBooking(user,body);
    }
    @PostMapping("/customer/rent-checkouts")
    public Map<String,Object> rent(@AuthenticationPrincipal UUID user,@Valid @RequestBody MarketplaceService.RentInput body) {
        return service.startRent(user,body);
    }
    @GetMapping("/customer/checkouts/{id}")
    public Map<String,Object> checkout(@AuthenticationPrincipal UUID user,@PathVariable UUID id) { return service.checkout(user,id); }
    @GetMapping("/owner/checkouts/{id}")
    public Map<String,Object> ownerCheckout(@AuthenticationPrincipal UUID user,@PathVariable UUID id) {
        return service.ownerCheckout(access.owner(user),id);
    }
    @PostMapping("/customer/checkouts/{id}/reconcile")
    public Map<String,Object> reconcile(@AuthenticationPrincipal UUID user,@PathVariable UUID id) {
        service.checkout(user,id); service.reconcile(id); return service.checkout(user,id);
    }
    @PostMapping("/customer/checkouts/{id}/cancel")
    public Map<String,Object> cancel(@AuthenticationPrincipal UUID user,@PathVariable UUID id) {
        service.cancel(user,id); return service.checkout(user,id);
    }
    @PostMapping("/owner/walk-in-bookings")
    public Map<String,Object> walkIn(@AuthenticationPrincipal UUID user,@Valid @RequestBody MarketplaceService.WalkInInput body) {
        return service.walkIn(access.owner(user),body);
    }
    @PostMapping("/owner/bookings/{id}/check-in")
    public void checkIn(@AuthenticationPrincipal UUID user,@PathVariable UUID id) { service.checkIn(access.owner(user),id); }
    @PostMapping("/owner/checkouts/{id}/refund")
    public void refund(@AuthenticationPrincipal UUID user,@PathVariable UUID id,@Valid @RequestBody MarketplaceService.RefundInput body) {
        service.ownerRefund(access.owner(user),id,body);
    }
    @GetMapping("/owner/settlement-statement")
    public Map<String,Object> statement(@AuthenticationPrincipal UUID user) { return ledger.statement(access.owner(user)); }
    @PostMapping("/admin/settlements/test-run")
    public void simulate(@AuthenticationPrincipal UUID user,@RequestParam LocalDate weekStart) {
        access.admin(user); gateway.requireEnabled();
        for (UUID owner:jdbc.queryForList("SELECT id FROM owner_profiles",UUID.class)) ledger.simulateWeek(owner,weekStart);
    }
    public record EnquiryInput(UUID roomId,LocalDate moveInDate,boolean withFood) {}
    @PostMapping("/customer/booking-enquiries")
    public Map<String,Object> enquire(@AuthenticationPrincipal UUID user,@RequestBody EnquiryInput body) {
        policy.requireInstant();
        LocalDate today=LocalDate.now(MarketplacePolicy.ZONE);
        if (body.moveInDate()==null || !body.moveInDate().isAfter(today.plusDays(7)) || body.moveInDate().isAfter(today.plusDays(365)))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Future enquiries must be 8 to 365 days ahead; no bed is reserved");
        List<Map<String,Object>> rows=jdbc.queryForList("""
                INSERT INTO booking_enquiries(customer_id,room_id,move_in_date,with_food)
                SELECT ?,r.id,?,? FROM rooms r JOIN properties p ON p.id=r.property_id
                WHERE r.id=? AND r.active AND p.active AND (NOT ? OR r.monthly_rent_with_food IS NOT NULL)
                ON CONFLICT(customer_id,room_id,move_in_date) DO UPDATE SET with_food=EXCLUDED.with_food RETURNING id
                """,user,body.moveInDate(),body.withFood(),body.roomId(),body.withFood());
        if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND,"Active room not found");
        return rows.get(0);
    }
    @GetMapping("/customer/booking-enquiries")
    public List<Map<String,Object>> enquiries(@AuthenticationPrincipal UUID user) { return enquiriesFor("e.customer_id",user); }
    @GetMapping("/owner/booking-enquiries")
    public List<Map<String,Object>> ownerEnquiries(@AuthenticationPrincipal UUID user) { return enquiriesFor("p.owner_id",access.owner(user)); }
    private List<Map<String,Object>> enquiriesFor(String column,UUID id) {
        return jdbc.queryForList("""
                SELECT e.id,p.name AS "propertyName",r.name AS "roomName",e.move_in_date AS "moveInDate",
                  e.with_food AS "withFood",u.full_name AS "tenantName",u.phone_number AS "tenantPhone"
                FROM booking_enquiries e JOIN rooms r ON r.id=e.room_id JOIN properties p ON p.id=r.property_id
                JOIN users u ON u.id=e.customer_id WHERE
                """+column+"=? ORDER BY e.created_at DESC LIMIT 100",id);
    }
}
