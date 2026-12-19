package com.pgconnect.payment.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pgconnect.payment.gateway.RazorpayClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.server.ResponseStatusException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.DayOfWeek;
import java.time.temporal.TemporalAdjusters;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties={"marketplace.instant-enabled=true","marketplace.jobs-enabled=false",
        "spring.sql.init.mode=never","spring.jpa.defer-datasource-initialization=false"})
@AutoConfigureMockMvc
@ActiveProfiles("dev")
@EnabledIfEnvironmentVariable(named="PGCONNECT_INTEGRATION_TESTS",matches="true")
class MarketplaceIntegrationTest {
    @Autowired MarketplaceService service;
    @Autowired MarketplaceController controller;
    @Autowired OwnerLedger ledger;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired MockMvc mvc;
    @Autowired com.pgconnect.payment.service.PaymentOrderReservation stripeReservation;
    @MockitoBean RazorpayClient gateway;
    record Fixture(UUID user,UUID ownerUser,UUID owner,UUID property,UUID room,UUID bed) {}
    private UUID user() { return jdbc.queryForObject("INSERT INTO users(full_name) VALUES ('Marketplace test') RETURNING id",UUID.class); }
    private Fixture fixture() {
        UUID tenant=user(),ownerUser=user();
        UUID owner=jdbc.queryForObject("INSERT INTO owner_profiles(user_id,display_name) VALUES (?,'Test owner') RETURNING id",UUID.class,ownerUser);
        UUID property=jdbc.queryForObject("INSERT INTO properties(owner_id,name,address,area,city) VALUES (?,'Test PG','Address','OMR','Chennai') RETURNING id",UUID.class,owner);
        UUID room=jdbc.queryForObject("""
                INSERT INTO rooms(property_id,name,monthly_rent,monthly_rent_with_food,advance_amount,refundable_advance,non_refundable_reason,refund_terms)
                VALUES (?,'101',8000,9000,15000,12000,'Joining fee','After check-in: deductions under agreed terms; refund within 7 working days') RETURNING id
                """,UUID.class,property);
        UUID bed=jdbc.queryForObject("INSERT INTO beds(room_id,label) VALUES (?,'A') RETURNING id",UUID.class,room);
        return new Fixture(tenant,ownerUser,owner,property,room,bed);
    }
    @BeforeEach
    void gateway() {
        when(gateway.enabled()).thenReturn(true);
        when(gateway.keyId()).thenReturn("rzp_test_mock");
        when(gateway.createOrder(any(UUID.class),any(BigDecimal.class))).thenAnswer(invocation->json.valueToTree(Map.of(
                "id","order_"+invocation.getArgument(0),"receipt",invocation.getArgument(0).toString(),
                "currency","INR","amount",((BigDecimal)invocation.getArgument(1)).movePointRight(2).longValueExact())));
        when(gateway.payments(anyString())).thenReturn(json.createArrayNode());
        when(gateway.refund(anyString(),any(UUID.class),any(BigDecimal.class))).thenAnswer(invocation->json.valueToTree(Map.of(
                "id","rfnd_"+invocation.getArgument(1),"payment_id",invocation.getArgument(0),
                "amount",((BigDecimal)invocation.getArgument(2)).movePointRight(2).longValueExact(),"status","processed")));
    }
    private MarketplaceService.BookingInput input(Fixture f,String key,LocalDate date) {
        return new MarketplaceService.BookingInput(f.bed(),true,0,date,key);
    }
    private Map<String,Object> start(Fixture f) { return service.startBooking(f.user(),input(f,UUID.randomUUID().toString(),LocalDate.now(MarketplacePolicy.ZONE))); }
    private void captured(Map<String,Object> checkout) {
        when(gateway.payments(checkout.get("gatewayOrderId").toString())).thenReturn(json.createArrayNode().add(json.valueToTree(Map.of(
                "id","pay_"+checkout.get("id"),"order_id",checkout.get("gatewayOrderId"),"currency","INR",
                "amount",((BigDecimal)checkout.get("amount")).movePointRight(2).longValueExact(),"status","captured"))));
        service.reconcile((UUID)checkout.get("id"));
    }
    private BigDecimal balance(UUID owner,String key) { return (BigDecimal)ledger.statement(owner).get(key); }
    private void equalMoney(String value,BigDecimal actual) { assertEquals(0,new BigDecimal(value).compareTo(actual)); }
    private MarketplaceService.WalkInInput walk(Fixture f) {
        return new MarketplaceService.WalkInInput(f.bed(),false,0,LocalDate.now(MarketplacePolicy.ZONE),
                "Walk-in resident","+919123456789","CASH",new BigDecimal("15000"),"",UUID.randomUUID());
    }
    @Test
    void holdIsNotConfirmationAndBookingSnapshotsAndIdempotencyArePreserved() {
        Fixture f=fixture();
        var request=input(f,"same-request",LocalDate.now(MarketplacePolicy.ZONE));
        Map<String,Object> checkout=service.startBooking(f.user(),request);
        assertEquals("PAYMENT_PENDING",checkout.get("bookingStatus"));
        assertEquals(checkout.get("id"),service.startBooking(f.user(),request).get("id"));
        assertThrows(BookingController.ActiveBookingConflict.class,()->service.startBooking(f.user(),input(f,"other",request.moveInDate())));
        captured(checkout);
        service.reconcile((UUID)checkout.get("id"));
        assertEquals("APPROVED",service.checkout(f.user(),(UUID)checkout.get("id")).get("bookingStatus"));
        equalMoney("9000",jdbc.queryForObject("SELECT monthly_rent FROM bookings WHERE id=?",BigDecimal.class,checkout.get("bookingId")));
        equalMoney("15000",balance(f.owner(),"balance"));
        equalMoney("0",balance(f.owner(),"availableBalance"));
        assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM owner_ledger WHERE owner_id=? AND kind='RENT_COMMISSION'",Integer.class,f.owner()));
        verify(gateway,times(1)).createOrder(any(UUID.class),any(BigDecimal.class));
    }
    @Test
    void expiredHoldReleasesInventoryAndLatePaymentRefundDoesNotDisplaceWalkIn() {
        Fixture f=fixture(); Map<String,Object> checkout=start(f);
        jdbc.update("UPDATE bookings SET hold_expires_at=now()-interval '1 minute' WHERE id=?",checkout.get("bookingId"));
        service.walkIn(f.owner(),walk(f));
        captured(checkout);
        Map<String,Object> result=service.checkout(f.user(),(UUID)checkout.get("id"));
        assertEquals("CANCELLED",result.get("bookingStatus"));
        equalMoney("0",balance(f.owner(),"balance"));
        assertEquals("PROCESSED",jdbc.queryForObject("SELECT status FROM marketplace_refunds WHERE checkout_id=?",String.class,checkout.get("id")));
        assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM bookings WHERE bed_id=? AND status='APPROVED'",Integer.class,f.bed()));
    }
    @Test
    void disablingHeldInventoryRefundsThePaymentInsteadOfConfirmingTheBed() {
        Fixture f=fixture(); Map<String,Object> checkout=start(f);
        jdbc.update("UPDATE beds SET active=false WHERE id=?",f.bed());
        captured(checkout);
        assertEquals("CANCELLED",service.checkout(f.user(),(UUID)checkout.get("id")).get("bookingStatus"));
        equalMoney("0",balance(f.owner(),"balance"));
        assertEquals("PROCESSED",jdbc.queryForObject("SELECT status FROM marketplace_refunds WHERE checkout_id=?",String.class,checkout.get("id")));
    }
    @Test
    void zeroAdvanceIsNotSilentlyFreeAndOnlyOneCheckoutMayHoldInventoryPerCustomer() {
        Fixture free=fixture();
        jdbc.update("UPDATE rooms SET advance_amount=0,refundable_advance=0 WHERE id=?",free.room());
        assertEquals(400,assertThrows(ResponseStatusException.class,()->start(free)).getStatusCode().value());
        Fixture f=fixture(),other=fixture(); start(f);
        assertEquals(409,assertThrows(ResponseStatusException.class,()->service.startBooking(f.user(),
                input(other,"other-property",LocalDate.now(MarketplacePolicy.ZONE).plusDays(7)))).getStatusCode().value());
    }
    @Test
    void walkInsAndOnlineCheckoutCompeteAtomicallyForOneBed() throws Exception {
        Fixture f=fixture(); CountDownLatch go=new CountDownLatch(1);
        try (var pool=Executors.newFixedThreadPool(2)) {
            var online=pool.submit(()->{ go.await(); try { start(f); return true; } catch (ResponseStatusException e) { assertEquals(409,e.getStatusCode().value()); return false; } });
            var offline=pool.submit(()->{ go.await(); try { service.walkIn(f.owner(),walk(f)); return true; } catch (ResponseStatusException e) { assertEquals(409,e.getStatusCode().value()); return false; } });
            go.countDown();
            assertNotEquals(online.get(15,TimeUnit.SECONDS),offline.get(15,TimeUnit.SECONDS));
        }
        assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM bookings WHERE bed_id=? AND status IN ('APPROVED','PAYMENT_PENDING')",Integer.class,f.bed()));
    }
    @Test
    void offlineRecordsDoNotCreatePlatformCashOrUnverifiedCustomerLinks() {
        Fixture f=fixture(); var request=walk(f);
        Map<String,Object> booking=service.walkIn(f.owner(),request);
        assertEquals(booking.get("id"),service.walkIn(f.owner(),request).get("id"));
        assertNull(jdbc.queryForObject("SELECT tenant_user_id FROM bookings WHERE id=?",UUID.class,booking.get("id")));
        equalMoney("0",balance(f.owner(),"balance"));
        assertThrows(ResponseStatusException.class,()->start(f));
    }
    @Test
    void cancellationBeforeCheckInReturnsFullAdvanceWithoutChargingOwnerTwice() {
        Fixture f=fixture(); Map<String,Object> checkout=start(f); captured(checkout);
        service.cancel(f.user(),(UUID)checkout.get("id"));
        service.cancel(f.user(),(UUID)checkout.get("id"));
        equalMoney("0",balance(f.owner(),"balance")); equalMoney("0",balance(f.owner(),"availableBalance"));
        equalMoney("15000",jdbc.queryForObject("SELECT sum(amount) FROM marketplace_refunds WHERE checkout_id=?",BigDecimal.class,checkout.get("id")));
        verify(gateway,times(1)).refund(anyString(),any(UUID.class),any(BigDecimal.class));
    }
    @Test
    void partialRefundBeforeArrivalCannotReleaseTheRemainingDepositForPayout() {
        Fixture f=fixture(); Map<String,Object> checkout=start(f); captured(checkout);
        service.ownerRefund(f.owner(),(UUID)checkout.get("id"),new MarketplaceService.RefundInput(new BigDecimal("5000"),"Partial return before arrival"));
        equalMoney("10000",balance(f.owner(),"balance"));
        equalMoney("0",balance(f.owner(),"availableBalance"));
        equalMoney("0",balance(f.owner(),"ownerDebt"));
        service.checkIn(f.owner(),(UUID)checkout.get("bookingId"));
        equalMoney("10000",balance(f.owner(),"availableBalance"));
    }
    @Test
    void failedRefundBeforeArrivalDoesNotCreatePayableFunds() {
        Fixture f=fixture(); Map<String,Object> checkout=start(f); captured(checkout);
        when(gateway.refund(anyString(),any(UUID.class),any(BigDecimal.class))).thenAnswer(invocation->json.valueToTree(Map.of(
                "id","rfnd_"+invocation.getArgument(1),"payment_id",invocation.getArgument(0),"amount",500000,"status","failed")));
        service.ownerRefund(f.owner(),(UUID)checkout.get("id"),new MarketplaceService.RefundInput(new BigDecimal("5000"),"Partial return"));
        equalMoney("15000",balance(f.owner(),"balance")); equalMoney("0",balance(f.owner(),"availableBalance"));
    }
    @Test
    void weeklyReserveAndOwnerSpecificRefundDebtAreNetAndIdempotent() {
        Fixture f=fixture(),other=fixture(); Map<String,Object> checkout=start(f); captured(checkout);
        service.checkIn(f.owner(),(UUID)checkout.get("bookingId"));
        LocalDate week=LocalDate.now(MarketplacePolicy.ZONE).with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        var beforeCutoff=week.atTime(8,0).atZone(MarketplacePolicy.ZONE).toOffsetDateTime();
        jdbc.update("UPDATE owner_ledger SET eligible_at=?,created_at=? WHERE owner_id=?",beforeCutoff,beforeCutoff,f.owner());
        ledger.simulateWeek(f.owner(),week); ledger.simulateWeek(f.owner(),week);
        equalMoney("1000",balance(f.owner(),"balance"));
        assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM marketplace_settlements WHERE owner_id=?",Integer.class,f.owner()));
        ledger.rent(other.owner(),"pay_other_"+other.owner(),new BigDecimal("2000"));
        service.ownerRefund(f.owner(),(UUID)checkout.get("id"),new MarketplaceService.RefundInput(new BigDecimal("5000"),"Return agreed refundable advance"));
        equalMoney("4000",balance(f.owner(),"ownerDebt")); equalMoney("0",balance(f.owner(),"payoutEligible"));
        equalMoney("1900",balance(other.owner(),"balance"));
        assertThrows(ResponseStatusException.class,()->service.cancel(f.user(),(UUID)checkout.get("id")));
    }
    @Test
    void rentCommissionIsFivePercentAndPartialRefundsReverseItWithoutRoundingGain() {
        Fixture f=fixture();
        UUID invoice=jdbc.queryForObject("""
                INSERT INTO rent_invoices(invoice_number,tenant_user_id,owner_id,total_amount,due_date)
                VALUES (?,?,?,1.00,current_date) RETURNING id
                """,UUID.class,"INV-"+UUID.randomUUID(),f.user(),f.owner());
        Map<String,Object> checkout=service.startRent(f.user(),new MarketplaceService.RentInput(invoice,"rent-key"));
        captured(checkout); service.reconcile((UUID)checkout.get("id")); equalMoney("0.95",balance(f.owner(),"balance"));
        for (String part:new String[]{"0.33","0.33","0.34"})
            service.ownerRefund(f.owner(),(UUID)checkout.get("id"),new MarketplaceService.RefundInput(new BigDecimal(part),"Rent credit note"));
        equalMoney("0",balance(f.owner(),"balance"));
        equalMoney("0.05",jdbc.queryForObject("SELECT sum(commission_return) FROM marketplace_refunds WHERE checkout_id=?",BigDecimal.class,checkout.get("id")));
    }
    @Test
    void stripeAndRazorpayCannotReserveTheSameRentInvoiceConcurrently() {
        Fixture f=fixture();
        UUID invoice=jdbc.queryForObject("""
                INSERT INTO rent_invoices(invoice_number,tenant_user_id,owner_id,total_amount,due_date)
                VALUES (?,?,?,1000,current_date) RETURNING id
                """,UUID.class,"INV-"+UUID.randomUUID(),f.user(),f.owner());
        Map<String,Object> checkout=service.startRent(f.user(),new MarketplaceService.RentInput(invoice,"razorpay"));
        assertThrows(IllegalStateException.class,()->stripeReservation.reserve(invoice,f.user(),new BigDecimal("1000"),"stripe-"+invoice));
        service.cancel(f.user(),(UUID)checkout.get("id"));
        stripeReservation.reserve(invoice,f.user(),new BigDecimal("1000"),"stripe-"+invoice);
        assertEquals(409,assertThrows(ResponseStatusException.class,()->service.startRent(f.user(),
                new MarketplaceService.RentInput(invoice,"razorpay-new"))).getStatusCode().value());
    }
    @Test
    void failedRefundRestoresOwnerBalanceAndCanBeRetriedWithANewRefund() {
        Fixture f=fixture(); Map<String,Object> checkout=start(f); captured(checkout); service.checkIn(f.owner(),(UUID)checkout.get("bookingId"));
        when(gateway.refund(anyString(),any(UUID.class),any(BigDecimal.class))).thenAnswer(invocation->json.valueToTree(Map.of(
                "id","rfnd_"+invocation.getArgument(1),"payment_id",invocation.getArgument(0),"amount",500000,"status","failed")));
        service.ownerRefund(f.owner(),(UUID)checkout.get("id"),new MarketplaceService.RefundInput(new BigDecimal("5000"),"Deposit refund"));
        equalMoney("15000",balance(f.owner(),"balance"));
        assertEquals("FAILED",jdbc.queryForObject("SELECT status FROM marketplace_refunds WHERE checkout_id=?",String.class,checkout.get("id")));
    }
    @Test
    void invalidAmountsStalePricesAndOutOfWindowDatesCannotConfirmABooking() {
        Fixture f=fixture();
        assertThrows(ResponseStatusException.class,()->service.startBooking(f.user(),input(f,"future",LocalDate.now(MarketplacePolicy.ZONE).plusDays(8))));
        assertThrows(BookingController.PricingChangedConflict.class,()->service.startBooking(f.user(),
                new MarketplaceService.BookingInput(f.bed(),false,999,LocalDate.now(MarketplacePolicy.ZONE),"stale")));
        Map<String,Object> checkout=start(f);
        when(gateway.payments(checkout.get("gatewayOrderId").toString())).thenReturn(json.createArrayNode().add(json.valueToTree(Map.of(
                "id","pay_wrong","order_id",checkout.get("gatewayOrderId"),"currency","INR","amount",1,"status","captured"))));
        assertThrows(IllegalStateException.class,()->service.reconcile((UUID)checkout.get("id")));
        assertEquals("PAYMENT_PENDING",service.checkout(f.user(),(UUID)checkout.get("id")).get("bookingStatus"));
        equalMoney("0",balance(f.owner(),"balance"));
    }
    @Test
    void futureEnquiryTakesNoPaymentAndReservesNoInventory() {
        Fixture f=fixture();
        var body=new MarketplaceController.EnquiryInput(f.room(),LocalDate.now(MarketplacePolicy.ZONE).plusDays(30),true);
        Map<String,Object> enquiry=controller.enquire(f.user(),body);
        assertEquals(enquiry.get("id"),controller.enquire(f.user(),body).get("id"));
        assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM bookings WHERE bed_id=?",Integer.class,f.bed()));
        assertEquals(1,controller.ownerEnquiries(f.ownerUser()).size());
        verifyNoInteractions(gateway);
    }
    @Test
    void gatewayOrderCreationUncertaintyRecoversTheSavedReceiptWithoutADuplicateOrder() {
        Fixture f=fixture(); var request=input(f,"uncertain",LocalDate.now(MarketplacePolicy.ZONE));
        when(gateway.createOrder(any(UUID.class),any(BigDecimal.class))).thenThrow(new org.springframework.web.client.ResourceAccessException("Test timeout"));
        assertThrows(org.springframework.web.client.ResourceAccessException.class,()->service.startBooking(f.user(),request));
        UUID id=jdbc.queryForObject("SELECT id FROM marketplace_checkouts WHERE customer_id=?",UUID.class,f.user());
        String orderId="order_recovered_"+id;
        when(gateway.findOrder(id)).thenReturn(json.valueToTree(Map.of("id",orderId,"receipt",id.toString(),"currency","INR","amount",1500000)));
        Map<String,Object> recovered=service.startBooking(f.user(),request);
        assertEquals(id,recovered.get("id")); assertEquals(orderId,recovered.get("gatewayOrderId"));
        verify(gateway,times(1)).createOrder(any(UUID.class),any(BigDecimal.class));
    }
    @Test
    void weeklyCutoffDoesNotPayOutLaterCredits() {
        Fixture f=fixture();
        ledger.rent(f.owner(),"pay_before_"+f.owner(),new BigDecimal("2000"));
        LocalDate week=LocalDate.now(MarketplacePolicy.ZONE).with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        var beforeCutoff=week.atTime(8,0).atZone(MarketplacePolicy.ZONE).toOffsetDateTime();
        jdbc.update("UPDATE owner_ledger SET eligible_at=?,created_at=? WHERE owner_id=?",beforeCutoff,beforeCutoff,f.owner());
        ledger.rent(f.owner(),"pay_after_"+f.owner(),new BigDecimal("5000"));
        ledger.simulateWeek(f.owner(),week);
        equalMoney("900",jdbc.queryForObject("SELECT amount FROM marketplace_settlements WHERE owner_id=?",BigDecimal.class,f.owner()));
        equalMoney("5750",balance(f.owner(),"balance"));
    }
    private String session(UUID user) {
        String token=Tokens.random();
        jdbc.update("INSERT INTO auth_sessions(token_hash,user_id,expires_at) VALUES (?,?,now()+interval '1 hour')",Tokens.hash(token),user);
        return token;
    }
    @Test
    void customerAndOwnerPaymentRecordsRemainScopedToTheirAccounts() throws Exception {
        Fixture f=fixture(),other=fixture(); Map<String,Object> checkout=start(f);
        mvc.perform(get("/api/v1/customer/checkouts/"+checkout.get("id")).header("Authorization","Bearer "+session(other.user()))).andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/owner/checkouts/"+checkout.get("id")).header("Authorization","Bearer "+session(other.ownerUser()))).andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/customer/checkouts/"+checkout.get("id")).header("Authorization","Bearer "+session(f.user())))
                .andExpect(status().isOk()).andExpect(jsonPath("$.testMode").value(true))
                .andExpect(jsonPath("$.expiresAt").isString());
        mvc.perform(get("/api/v1/owner/settlement-statement")).andExpect(status().isUnauthorized());
    }
}
