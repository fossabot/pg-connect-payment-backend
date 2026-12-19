package com.pgconnect.payment.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import com.google.firebase.messaging.FirebaseMessaging;
import com.google.firebase.messaging.FirebaseMessagingException;
import com.google.firebase.messaging.MessagingErrorCode;
import org.springframework.web.server.ResponseStatusException;
import java.time.LocalDate;
import java.util.Map;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties={"spring.sql.init.mode=never","spring.jpa.defer-datasource-initialization=false",
        "marketplace.jobs-enabled=false","operations.push.enabled=false"})
@AutoConfigureMockMvc
@ActiveProfiles("dev")
@EnabledIfEnvironmentVariable(named="PGCONNECT_INTEGRATION_TESTS",matches="true")
class OperationsIntegrationTest {
    @Autowired JdbcTemplate jdbc;
    @Autowired OperationsController ops;
    @Autowired OperationsJobs jobs;
    @Autowired MockMvc mvc;
    @MockitoBean FirebaseMessaging pushSender;
    record Fixture(UUID customer,UUID ownerUser,UUID owner,UUID bed) {}
    private UUID user(boolean admin) {
        return jdbc.queryForObject("INSERT INTO users(full_name,phone_number,is_admin) VALUES ('Ops test',?,?) RETURNING id",
                UUID.class,"+91"+UUID.randomUUID().toString().replace("-","").substring(0,10),admin);
    }
    private Fixture fixture() {
        UUID customer=user(false),ownerUser=user(false);
        UUID owner=jdbc.queryForObject("INSERT INTO owner_profiles(user_id,display_name) VALUES (?,'Ops owner') RETURNING id",UUID.class,ownerUser);
        UUID property=jdbc.queryForObject("INSERT INTO properties(owner_id,name,address,area,city) VALUES (?,'Ops PG','Address','Adyar','Chennai') RETURNING id",UUID.class,owner);
        UUID room=jdbc.queryForObject("INSERT INTO rooms(property_id,name,monthly_rent) VALUES (?,'101',8000) RETURNING id",UUID.class,property);
        UUID bed=jdbc.queryForObject("INSERT INTO beds(room_id,label) VALUES (?,'A') RETURNING id",UUID.class,room);
        return new Fixture(customer,ownerUser,owner,bed);
    }
    private String token(UUID user) {
        String token=Tokens.random();
        jdbc.update("INSERT INTO auth_sessions(token_hash,user_id,expires_at) VALUES (?,?,now()+interval '1 hour')",Tokens.hash(token),user);
        return token;
    }
    private UUID booking(Fixture f) {
        return jdbc.queryForObject("INSERT INTO bookings(tenant_user_id,bed_id) VALUES (?,?) RETURNING id",UUID.class,f.customer(),f.bed());
    }
    @Test void bookingEventsAreDurableScopedAndIdempotent() {
        Fixture f=fixture(); UUID id=booking(f);
        jdbc.update("UPDATE bookings SET status='APPROVED' WHERE id=?",id);
        jdbc.update("UPDATE bookings SET status='APPROVED' WHERE id=?",id);
        assertEquals(2L,ops.notifications(f.customer(),0).get("unreadCount"));
        assertEquals(2L,ops.notifications(f.ownerUser(),0).get("unreadCount"));
        UUID notification=jdbc.queryForObject("SELECT id FROM notifications WHERE user_id=? AND event_key=?",UUID.class,f.customer(),"booking:"+id+":APPROVED");
        assertEquals(404,assertThrows(ResponseStatusException.class,()->ops.read(f.ownerUser(),notification)).getStatusCode().value());
        ops.read(f.customer(),notification); ops.read(f.customer(),notification);
        assertEquals(1L,ops.notifications(f.customer(),0).get("unreadCount"));
    }
    @Test void remindersAreDailyAndOnlyForUnpaidDueSoonInvoices() {
        Fixture f=fixture();
        for (int days:new int[]{-1,3,7}) jdbc.update("""
                INSERT INTO rent_invoices(invoice_number,tenant_user_id,owner_id,total_amount,due_date)
                VALUES (?,?,?,8000,?)
                ""","OPS-"+UUID.randomUUID(),f.customer(),f.owner(),LocalDate.now(MarketplacePolicy.ZONE).plusDays(days));
        jobs.reminders(); jobs.reminders();
        assertEquals(2,jdbc.queryForObject("SELECT count(*) FROM notifications WHERE user_id=? AND kind='RENT'",Integer.class,f.customer()));
        jdbc.update("UPDATE rent_invoices SET amount_paid=total_amount,status='PAID' WHERE tenant_user_id=?",f.customer());
        jdbc.update("DELETE FROM notifications WHERE user_id=?",f.customer());
        jobs.reminders();
        assertEquals(0L,ops.notifications(f.customer(),0).get("unreadCount"));
    }
    @Test void receiptsRequireVerifiedGatewayStatusAndCorrectAccount() {
        Fixture f=fixture(); UUID b=booking(f),checkout=UUID.randomUUID();
        jdbc.update("INSERT INTO marketplace_checkouts(id,customer_id,booking_id,idempotency_key,amount) VALUES (?,?,?,'ops',15000)",checkout,f.customer(),b);
        assertTrue(ops.receipts(f.customer(),0).isEmpty());
        jdbc.update("UPDATE marketplace_checkouts SET status='PAID',gateway_payment_id=? WHERE id=?","pay_"+checkout,checkout);
        assertEquals(1,ops.receipts(f.customer(),0).size());
        assertEquals(Boolean.TRUE,ops.receipt(f.ownerUser(),"PAYMENT",checkout).get("testMode"));
        assertEquals(404,assertThrows(ResponseStatusException.class,()->ops.receipt(user(false),"PAYMENT",checkout)).getStatusCode().value());
        UUID refund=UUID.randomUUID();
        jdbc.update("INSERT INTO marketplace_refunds(id,checkout_id,amount,reason,owner_debit) VALUES (?, ?,1000,'Ops refund',true)",refund,checkout);
        assertEquals(1,ops.receipts(f.customer(),0).size());
        jdbc.update("UPDATE marketplace_refunds SET status='PROCESSED',gateway_refund_id=? WHERE id=?","rfnd_"+refund,refund);
        assertEquals(2,ops.receipts(f.customer(),0).size());
    }
    @Test void supportIsScopedAndAdminRepliesNotify() throws Exception {
        UUID customer=user(false),stranger=user(false),admin=user(true);
        UUID ticket=(UUID)ops.createTicket(customer,new OperationsController.Ticket("Refund help","REFUND","Please check my refund")).get("id");
        mvc.perform(get("/api/v1/support/tickets/"+ticket).header("Authorization","Bearer "+token(stranger))).andExpect(status().isNotFound());
        mvc.perform(post("/api/v1/admin/support/tickets/"+ticket+"/messages").header("Authorization","Bearer "+token(admin))
                .contentType("application/json").content("{\"message\":\"We are reviewing it\"}")).andExpect(status().isOk());
        assertEquals(1L,ops.notifications(customer,0).get("unreadCount"));
        ops.ticketStatus(admin,ticket,new OperationsController.TicketStatus("RESOLVED"));
        mvc.perform(post("/api/v1/support/tickets/"+ticket+"/messages").header("Authorization","Bearer "+token(customer))
                .contentType("application/json").content("{\"message\":\"Thanks\"}")).andExpect(status().isConflict());
    }
    @Test void deletionBlocksActiveBookingsAndDoesNotDestroyFinancialHistory() {
        Fixture f=fixture(); UUID booking=booking(f),admin=user(true);
        UUID deletion=(UUID)ops.requestDeletion(f.customer(),new OperationsController.Deletion("Delete my account")).get("id");
        assertThrows(ResponseStatusException.class,()->ops.reviewDeletion(admin,deletion,new OperationsController.Review("APPROVE","Reviewed")));
        jdbc.update("UPDATE bookings SET status='CANCELLED' WHERE id=?",booking);
        ops.reviewDeletion(admin,deletion,new OperationsController.Review("APPROVE","Reviewed"));
        assertEquals("Deleted account",jdbc.queryForObject("SELECT full_name FROM users WHERE id=?",String.class,f.customer()));
        assertNull(jdbc.queryForObject("SELECT phone_number FROM users WHERE id=?",String.class,f.customer()));
        assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM bookings WHERE id=?",Integer.class,booking));
        assertThrows(org.springframework.dao.DataIntegrityViolationException.class,()->booking(f));
    }
    @Test void deletionRevokesSessionsAndScrubsSupportData() throws Exception {
        UUID customer=user(false),admin=user(true); String token=token(customer);
        UUID ticket=(UUID)ops.createTicket(customer,new OperationsController.Ticket("My phone details","ACCOUNT","Private contact")).get("id");
        UUID id=(UUID)ops.requestDeletion(customer,new OperationsController.Deletion("Private reason")).get("id");
        ops.reviewDeletion(admin,id,new OperationsController.Review("APPROVE","Reviewed"));
        mvc.perform(get("/api/v1/me").header("Authorization","Bearer "+token)).andExpect(status().isUnauthorized());
        assertEquals("[Removed on account deletion]",jdbc.queryForObject("SELECT body FROM support_messages WHERE ticket_id=?",String.class,ticket));
        assertEquals("[Removed on account deletion]",jdbc.queryForObject("SELECT reason FROM account_deletion_requests WHERE id=?",String.class,id));
    }
    @Test void deletionPreservesCustomersUnreturnedRefundableAdvance() {
        Fixture f=fixture(); UUID booking=booking(f),checkout=UUID.randomUUID();
        jdbc.update("UPDATE bookings SET status='COMPLETED',checked_in_at=now(),refundable_advance=5000 WHERE id=?",booking);
        jdbc.update("""
                INSERT INTO marketplace_checkouts(id,customer_id,booking_id,idempotency_key,amount,status,gateway_payment_id)
                VALUES (?,?,?,'deposit-deletion',10000,'PAID',?)
                """,checkout,f.customer(),booking,"pay_"+checkout);
        UUID request=(UUID)ops.requestDeletion(f.customer(),new OperationsController.Deletion("Delete after departure")).get("id");
        UUID admin=user(true);
        assertEquals(409,assertThrows(ResponseStatusException.class,()->
                ops.reviewDeletion(admin,request,new OperationsController.Review("APPROVE","Reviewed"))).getStatusCode().value());
        UUID refund=UUID.randomUUID();
        jdbc.update("""
                INSERT INTO marketplace_refunds(id,checkout_id,amount,reason,owner_debit,status,gateway_refund_id)
                VALUES (?,?,5000,'Return refundable advance',false,'PROCESSED',?)
                """,refund,checkout,"rfnd_"+refund);
        ops.reviewDeletion(admin,request,new OperationsController.Review("APPROVE","Reviewed"));
        assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM marketplace_checkouts WHERE id=?",Integer.class,checkout));
        assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM marketplace_refunds WHERE id=?",Integer.class,refund));
    }
    @Test void ordinaryAccountsCannotReadAdminDataAndPushDoesNotPretendConfigured() throws Exception {
        UUID user=user(false);
        mvc.perform(get("/api/v1/admin/operations").header("Authorization","Bearer "+token(user))).andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/push-devices").header("Authorization","Bearer "+token(user))
                .contentType("application/json").content("{\"token\":\"example-token\"}")).andExpect(status().isServiceUnavailable());
        assertEquals(false,ops.notifications(user,0).get("pushConfigured"));
        UUID admin=user(true);
        for (String kind:new String[]{"bookings","payments","refunds","settlements","audit"})
            mvc.perform(get("/api/v1/admin/operations/"+kind).header("Authorization","Bearer "+token(admin)))
                    .andExpect(status().isOk()).andExpect(jsonPath("$").isArray());
    }
    @Test void pushRetriesPersistAndSharedDevicesNeverReceiveAnotherAccountsEvent() throws Exception {
        UUID customer=user(false),other=user(false),notification=UUID.randomUUID(),device=UUID.randomUUID();
        jdbc.update("INSERT INTO notifications(id,user_id,event_key,kind,title,body) VALUES (?,?,'push-test','BOOKING','Update','Body')",notification,customer);
        jdbc.update("INSERT INTO push_devices(id,user_id,token) VALUES (?,?,?)",device,other,"token-"+device);
        jdbc.update("INSERT INTO push_deliveries(notification_id,device_id) VALUES (?,?)",notification,device);
        jobs.push();
        verify(pushSender,never()).send(any());
        jdbc.update("UPDATE push_devices SET user_id=? WHERE id=?",customer,device);
        FirebaseMessagingException unavailable=mock(FirebaseMessagingException.class);
        when(unavailable.getMessagingErrorCode()).thenReturn(MessagingErrorCode.UNAVAILABLE);
        when(pushSender.send(any())).thenThrow(unavailable);
        for (int i=0;i<5;i++) {
            jdbc.update("UPDATE push_deliveries SET next_attempt_at=now() WHERE notification_id=? AND device_id=?",notification,device);
            jobs.push();
        }
        assertEquals("FAILED",jdbc.queryForObject("SELECT status FROM push_deliveries WHERE notification_id=? AND device_id=?",String.class,notification,device));
        assertEquals(5,jdbc.queryForObject("SELECT attempts FROM push_deliveries WHERE notification_id=? AND device_id=?",Integer.class,notification,device));
        UUID next=UUID.randomUUID();
        jdbc.update("INSERT INTO notifications(id,user_id,event_key,kind,title,body) VALUES (?,?,'push-success','BOOKING','Update','Body')",next,customer);
        doReturn("projects/test/messages/verified").when(pushSender).send(any());
        jobs.push();
        assertEquals("SENT",jdbc.queryForObject("SELECT status FROM push_deliveries WHERE notification_id=? AND device_id=?",String.class,next,device));
    }
}
