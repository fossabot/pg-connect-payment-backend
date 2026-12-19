package com.pgconnect.payment.core;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1")
@Validated
public class OperationsController {
    private final JdbcTemplate jdbc;
    private final Access access;
    private final ObjectProvider<FirebaseIdentity> firebase;
    private final boolean pushEnabled;
    private final String supportPhone;
    private final String supportEmail;
    public OperationsController(JdbcTemplate jdbc,Access access,ObjectProvider<FirebaseIdentity> firebase,
            @Value("${operations.push.enabled:false}") boolean pushEnabled,
            @Value("${operations.support.phone:}") String supportPhone,
            @Value("${operations.support.email:}") String supportEmail) {
        this.jdbc=jdbc; this.access=access; this.firebase=firebase; this.pushEnabled=pushEnabled;
        if (!supportPhone.isEmpty() && !supportPhone.matches("\\+[1-9][0-9]{7,14}"))
            throw new IllegalStateException("Support phone must be in international format");
        if (!supportEmail.isEmpty() && !supportEmail.matches("[^\\s@]+@[^\\s@]+\\.[^\\s@]+"))
            throw new IllegalStateException("Invalid support email configuration");
        this.supportPhone=supportPhone; this.supportEmail=supportEmail;
    }
    public record Device(@NotBlank @Size(max=4096) String token) {}
    public record Ticket(@NotBlank @Size(max=150) String subject,
            @NotNull @Pattern(regexp="BOOKING|PAYMENT|REFUND|ACCOUNT|OTHER") String category,
            @NotBlank @Size(max=3000) String message) {}
    public record Message(@NotBlank @Size(max=3000) String message) {}
    public record TicketStatus(@NotNull @Pattern(regexp="OPEN|IN_PROGRESS|RESOLVED") String status) {}
    public record Deletion(@NotBlank @Size(max=1000) String reason) {}
    public record Review(@NotNull @Pattern(regexp="APPROVE|REJECT") String decision,
                         @NotBlank @Size(max=1000) String note) {}
    private Map<String,Object> one(String sql,Object... args) {
        var rows=jdbc.queryForList(sql,args);
        if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND,"Record not found");
        return rows.get(0);
    }
    private void audit(UUID admin,String action,UUID id,String note) {
        jdbc.update("INSERT INTO admin_audit(admin_id,action,resource_id,note) VALUES (?,?,?,?)",admin,action,id,note);
    }
    private void notify(UUID user,String key,String kind,String title,String body,UUID resource) {
        jdbc.update("""
                INSERT INTO notifications(user_id,event_key,kind,title,body,resource_id)
                SELECT id,?,?,?,?,? FROM users WHERE id=? AND deleted_at IS NULL
                ON CONFLICT(user_id,event_key) DO NOTHING
                """,key,kind,title,body,resource,user);
    }
    @GetMapping("/notifications")
    public Map<String,Object> notifications(@AuthenticationPrincipal UUID user,@RequestParam(defaultValue="0") @Min(0) @Max(100000) int page) {
        return Map.of("items",jdbc.queryForList("""
                SELECT id,kind,title,body,resource_id AS "resourceId",read_at AS "readAt",created_at AS "createdAt"
                FROM notifications WHERE user_id=? ORDER BY created_at DESC,id LIMIT 50 OFFSET ?
                """,user,page*50),"unreadCount",jdbc.queryForObject(
                "SELECT count(*) FROM notifications WHERE user_id=? AND read_at IS NULL",Long.class,user),
                "pushConfigured",pushEnabled);
    }
    @PostMapping("/notifications/{id}/read")
    public void read(@AuthenticationPrincipal UUID user,@PathVariable UUID id) {
        Access.found(jdbc.update("UPDATE notifications SET read_at=COALESCE(read_at,now()) WHERE id=? AND user_id=?",id,user));
    }
    @PostMapping("/notifications/read-all")
    public void readAll(@AuthenticationPrincipal UUID user) {
        jdbc.update("UPDATE notifications SET read_at=now() WHERE user_id=? AND read_at IS NULL",user);
    }
    @PostMapping("/push-devices")
    public void registerDevice(@AuthenticationPrincipal UUID user,@Valid @RequestBody Device body) {
        if (!pushEnabled) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"Device push is not configured. The in-app inbox remains available.");
        jdbc.update("""
                INSERT INTO push_devices(user_id,token) VALUES (?,?)
                ON CONFLICT(token) DO UPDATE SET user_id=EXCLUDED.user_id,updated_at=now()
                """,user,body.token());
    }
    @DeleteMapping("/push-devices")
    public void removeDevice(@AuthenticationPrincipal UUID user,@Valid @RequestBody Device body) {
        jdbc.update("DELETE FROM push_devices WHERE user_id=? AND token=?",user,body.token());
    }
    @GetMapping("/support/contact")
    public Map<String,Object> contact() {
        return Map.of("phone",supportPhone,"email",supportEmail,
                "message",supportPhone.isEmpty() && supportEmail.isEmpty() ? "Direct contact details are not configured. Please open a support ticket." : "For booking, payment and account help.");
    }
    @GetMapping("/support/tickets")
    public List<Map<String,Object>> tickets(@AuthenticationPrincipal UUID user,@RequestParam(defaultValue="0") @Min(0) @Max(100000) int page) {
        return jdbc.queryForList("""
                SELECT id,subject,category,status,updated_at AS "updatedAt" FROM support_tickets
                WHERE user_id=? ORDER BY updated_at DESC,id LIMIT 50 OFFSET ?
                """,user,page*50);
    }
    @PostMapping("/support/tickets")
    @Transactional
    public Map<String,Object> createTicket(@AuthenticationPrincipal UUID user,@Valid @RequestBody Ticket body) {
        one("SELECT id FROM users WHERE id=? AND deleted_at IS NULL FOR UPDATE",user);
        if (jdbc.queryForObject("SELECT count(*) FROM support_tickets WHERE user_id=? AND status<>'RESOLVED'",Long.class,user)>=10)
            throw new ResponseStatusException(HttpStatus.CONFLICT,"Resolve existing tickets before opening more (maximum 10 active tickets).");
        UUID id=jdbc.queryForObject("INSERT INTO support_tickets(user_id,subject,category) VALUES (?,?,?) RETURNING id",
                UUID.class,user,body.subject().trim(),body.category());
        jdbc.update("INSERT INTO support_messages(ticket_id,author_id,from_admin,body) VALUES (?,?,false,?)",id,user,body.message().trim());
        return Map.of("id",id);
    }
    private Map<String,Object> ticket(UUID user,UUID id,boolean admin) {
        if (admin) { access.admin(user); return one("SELECT * FROM support_tickets WHERE id=?",id); }
        return one("SELECT * FROM support_tickets WHERE id=? AND user_id=?",id,user);
    }
    @GetMapping({"/support/tickets/{id}","/admin/support/tickets/{id}"})
    public Map<String,Object> ticketDetails(@AuthenticationPrincipal UUID user,@PathVariable UUID id,
            jakarta.servlet.http.HttpServletRequest request,@RequestParam(defaultValue="0") @Min(0) @Max(100000) int page) {
        var row=ticket(user,id,request.getRequestURI().contains("/admin/"));
        row.put("messages",jdbc.queryForList("""
                SELECT id,body,from_admin AS "fromAdmin",created_at AS "createdAt"
                FROM support_messages WHERE ticket_id=? ORDER BY created_at,id LIMIT 50 OFFSET ?
                """,id,page*50));
        return row;
    }
    @PostMapping({"/support/tickets/{id}/messages","/admin/support/tickets/{id}/messages"})
    @Transactional
    public void reply(@AuthenticationPrincipal UUID user,@PathVariable UUID id,@Valid @RequestBody Message body,
            jakarta.servlet.http.HttpServletRequest request) {
        boolean admin=request.getRequestURI().contains("/admin/");
        var scoped=ticket(user,id,admin);
        one("SELECT id FROM users WHERE id=? AND deleted_at IS NULL FOR SHARE",scoped.get("user_id"));
        var row=one("SELECT * FROM support_tickets WHERE id=? FOR UPDATE",id);
        if ("RESOLVED".equals(row.get("status"))) throw new ResponseStatusException(HttpStatus.CONFLICT,"This ticket is resolved. An administrator must reopen it before further replies.");
        UUID message=jdbc.queryForObject("INSERT INTO support_messages(ticket_id,author_id,from_admin,body) VALUES (?,?,?,?) RETURNING id",
                UUID.class,id,user,admin,body.message().trim());
        jdbc.update("UPDATE support_tickets SET updated_at=now() WHERE id=?",id);
        if (admin) {
            audit(user,"SUPPORT_REPLY",id,"Support reply recorded");
            notify((UUID)row.get("user_id"),"support:"+message,"SUPPORT","Support replied","Open Help and support to read your reply.",id);
        }
    }
    @GetMapping("/admin/support/tickets")
    public List<Map<String,Object>> adminTickets(@AuthenticationPrincipal UUID user,@RequestParam(defaultValue="0") @Min(0) @Max(100000) int page) {
        access.admin(user);
        return jdbc.queryForList("""
                SELECT t.id,t.subject,t.category,t.status,u.full_name AS "fullName",t.updated_at AS "updatedAt"
                FROM support_tickets t JOIN users u ON u.id=t.user_id WHERE u.deleted_at IS NULL
                ORDER BY t.updated_at DESC,t.id LIMIT 50 OFFSET ?
                """,page*50);
    }
    @PostMapping("/admin/support/tickets/{id}/status")
    @Transactional
    public void ticketStatus(@AuthenticationPrincipal UUID user,@PathVariable UUID id,@Valid @RequestBody TicketStatus body) {
        access.admin(user);
        var scoped=one("SELECT user_id FROM support_tickets WHERE id=?",id);
        one("SELECT id FROM users WHERE id=? AND deleted_at IS NULL FOR SHARE",scoped.get("user_id"));
        var row=one("SELECT * FROM support_tickets WHERE id=? FOR UPDATE",id);
        Access.found(jdbc.update("UPDATE support_tickets SET status=?,updated_at=now() WHERE id=?",body.status(),id));
        audit(user,"SUPPORT_STATUS",id,body.status());
        notify((UUID)row.get("user_id"),"support-status:"+UUID.randomUUID(),"SUPPORT","Support ticket updated",
                "Ticket status: "+body.status()+". Open Help and support for details.",id);
    }
    @GetMapping("/account/deletion")
    public Map<String,Object> deletion(@AuthenticationPrincipal UUID user) {
        return Map.of("requests",jdbc.queryForList("""
                SELECT id,status,reason,review_note AS "reviewNote",created_at AS "createdAt"
                FROM account_deletion_requests WHERE user_id=? ORDER BY created_at DESC LIMIT 20
                """,user),"blockers",blockers(user),"policy",
                "Admin-reviewed deletion. Active stays, payments, refunds and owner balances must be resolved first. Personal profile/support data is anonymized and access revoked; required booking, financial and audit records are retained.");
    }
    @PostMapping("/account/deletion")
    @Transactional
    public Map<String,Object> requestDeletion(@AuthenticationPrincipal UUID user,@Valid @RequestBody Deletion body) {
        one("SELECT id FROM users WHERE id=? AND deleted_at IS NULL FOR UPDATE",user);
        UUID id=jdbc.queryForObject("INSERT INTO account_deletion_requests(user_id,reason) VALUES (?,?) RETURNING id",UUID.class,user,body.reason().trim());
        notify(user,"deletion:"+id,"ACCOUNT","Deletion request received","Your account remains usable during review. Resolve outstanding obligations before approval.",id);
        return Map.of("id",id,"status","PENDING");
    }
    private Map<String,Object> blockers(UUID user) {
        return jdbc.queryForMap("""
                SELECT
                (SELECT count(*) FROM bookings bk JOIN beds b ON b.id=bk.bed_id JOIN rooms r ON r.id=b.room_id
                  JOIN properties p ON p.id=r.property_id JOIN owner_profiles o ON o.id=p.owner_id
                  WHERE (bk.tenant_user_id=? OR o.user_id=?) AND bk.status IN ('PENDING','PAYMENT_PENDING','APPROVED')) AS "activeBookings",
                (SELECT count(*) FROM rent_invoices i JOIN owner_profiles o ON o.id=i.owner_id
                  WHERE (i.tenant_user_id=? OR o.user_id=?) AND i.status IN ('UNPAID','PARTIALLY_PAID')) AS "unpaidInvoices",
                (SELECT count(*) FROM marketplace_checkouts c WHERE c.customer_id=? AND c.status IN ('CREATING','OPEN')) AS "openCheckouts",
                (SELECT count(*) FROM payment_orders po JOIN owner_profiles o ON o.id=po.owner_id
                  WHERE (po.payer_user_id=? OR o.user_id=?) AND po.status IN ('CREATED','ACTIVE')) AS "openPayments",
                (SELECT count(*) FROM marketplace_refunds f JOIN marketplace_checkouts c ON c.id=f.checkout_id
                  LEFT JOIN bookings bk ON bk.id=c.booking_id LEFT JOIN beds b ON b.id=bk.bed_id
                  LEFT JOIN rooms r ON r.id=b.room_id LEFT JOIN properties p ON p.id=r.property_id
                  LEFT JOIN rent_invoices i ON i.id=c.invoice_id JOIN owner_profiles o ON o.id=COALESCE(p.owner_id,i.owner_id)
                  WHERE (c.customer_id=? OR o.user_id=?) AND f.status='PENDING') AS "pendingRefunds",
                (SELECT count(*) FROM refunds f JOIN payment_transactions pt ON pt.id=f.payment_transaction_id
                  JOIN payment_orders po ON po.id=pt.payment_order_id JOIN owner_profiles o ON o.id=po.owner_id
                  WHERE (po.payer_user_id=? OR o.user_id=?) AND f.refund_status NOT IN ('SUCCESS','PROCESSED','FAILED','CANCELLED')) AS "otherRefunds",
                COALESCE((SELECT sum(l.amount) FROM owner_ledger l JOIN owner_profiles o ON o.id=l.owner_id WHERE o.user_id=?),0) AS "ownerBalance",
                (SELECT count(*) FROM owner_settlements s JOIN owner_profiles o ON o.id=s.owner_id
                  WHERE o.user_id=? AND s.settlement_status NOT IN ('SUCCESS','PAID','FAILED','CANCELLED')) AS "pendingSettlements",
                (SELECT count(*) FROM bookings bk JOIN marketplace_checkouts c ON c.booking_id=bk.id
                  WHERE bk.tenant_user_id=? AND c.status='PAID' AND bk.status IN ('CANCELLED','COMPLETED')
                    AND COALESCE((SELECT sum(f.amount) FROM marketplace_refunds f WHERE f.checkout_id=c.id AND f.status='PROCESSED'),0)
                      <CASE WHEN bk.checked_in_at IS NULL THEN c.amount ELSE bk.refundable_advance END) AS "refundableAdvances"
                """,user,user,user,user,user,user,user,user,user,user,user,user,user,user);
    }
    @GetMapping("/admin/account-deletions")
    public List<Map<String,Object>> deletions(@AuthenticationPrincipal UUID user,@RequestParam(defaultValue="0") @Min(0) @Max(100000) int page) {
        access.admin(user);
        return jdbc.queryForList("""
                SELECT d.id,d.user_id AS "userId",d.status,d.reason,d.review_note AS "reviewNote",u.full_name AS "fullName",
                  d.created_at AS "createdAt" FROM account_deletion_requests d JOIN users u ON u.id=d.user_id
                ORDER BY d.created_at DESC,d.id LIMIT 50 OFFSET ?
                """,page*50);
    }
    @GetMapping("/admin/account-deletions/{id}")
    public Map<String,Object> deletionDetails(@AuthenticationPrincipal UUID user,@PathVariable UUID id) {
        access.admin(user);
        var row=one("SELECT * FROM account_deletion_requests WHERE id=?",id);
        row.put("blockers",blockers((UUID)row.get("user_id")));
        return row;
    }
    @PostMapping("/admin/account-deletions/{id}/review")
    @Transactional
    public void reviewDeletion(@AuthenticationPrincipal UUID admin,@PathVariable UUID id,@Valid @RequestBody Review body) {
        access.admin(admin);
        var request=one("SELECT * FROM account_deletion_requests WHERE id=? AND status='PENDING' FOR UPDATE",id);
        UUID user=(UUID)request.get("user_id");
        var profile=one("SELECT * FROM users WHERE id=? FOR UPDATE",user);
        if (admin.equals(user)) throw new ResponseStatusException(HttpStatus.CONFLICT,"Another administrator must review your request.");
        if ("APPROVE".equals(body.decision())) {
            if (blockers(user).values().stream().anyMatch(value->new java.math.BigDecimal(value.toString()).signum()!=0))
                throw new ResponseStatusException(HttpStatus.CONFLICT,"Outstanding stays, payments, refunds or owner balances must be resolved before deletion.");
            if (Boolean.TRUE.equals(profile.get("is_admin")) && jdbc.queryForObject(
                    "SELECT count(*) FROM users WHERE is_admin AND deleted_at IS NULL",Long.class)<=1)
                throw new ResponseStatusException(HttpStatus.CONFLICT,"The last administrator cannot be deleted.");
            FirebaseIdentity identity=firebase.getIfAvailable();
            if (identity!=null && profile.get("firebase_uid") instanceof String uid) identity.disable(uid);
            jdbc.update("DELETE FROM auth_sessions WHERE user_id=?",user);
            jdbc.update("DELETE FROM dev_otp_challenges WHERE phone_number=?",profile.get("phone_number"));
            jdbc.update("DELETE FROM push_devices WHERE user_id=?",user);
            jdbc.update("DELETE FROM notifications WHERE user_id=?",user);
            jdbc.update("DELETE FROM saved_properties WHERE user_id=?",user);
            jdbc.update("DELETE FROM booking_enquiries WHERE customer_id=?",user);
            jdbc.update("UPDATE support_messages SET body='[Removed on account deletion]' WHERE author_id=? OR ticket_id IN (SELECT id FROM support_tickets WHERE user_id=?)",user,user);
            jdbc.update("UPDATE support_tickets SET subject='Deleted account',status='RESOLVED' WHERE user_id=?",user);
            jdbc.update("UPDATE account_deletion_requests SET reason='[Removed on account deletion]',review_note='Account anonymized; required records retained' WHERE user_id=?",user);
            jdbc.update("UPDATE owner_profiles SET display_name='Deleted owner' WHERE user_id=?",user);
            jdbc.update("UPDATE owner_applications SET display_name='Deleted account',status='REJECTED' WHERE user_id=?",user);
            jdbc.update("UPDATE properties SET active=false WHERE owner_id IN (SELECT id FROM owner_profiles WHERE user_id=?)",user);
            jdbc.update("UPDATE users SET full_name='Deleted account',phone_number=NULL,is_admin=false,deleted_at=now() WHERE id=?",user);
        }
        jdbc.update("""
                UPDATE account_deletion_requests SET status=?,review_note=?,reviewed_by=?,reviewed_at=now() WHERE id=?
                ""","APPROVE".equals(body.decision()) ? "APPROVED":"REJECTED",
                "APPROVE".equals(body.decision()) ? "Account anonymized; required records retained":body.note().trim(),admin,id);
        audit(admin,"ACCOUNT_DELETION_"+body.decision(),id,"APPROVE".equals(body.decision()) ? "Anonymized; records retained":body.note().trim());
        if ("REJECT".equals(body.decision())) notify(user,"deletion-review:"+id,"ACCOUNT","Deletion request reviewed","Open Account deletion to read the review.",id);
    }
    @GetMapping("/admin/operations")
    public Map<String,Object> overview(@AuthenticationPrincipal UUID user) {
        access.admin(user);
        return jdbc.queryForMap("""
                SELECT (SELECT count(*) FROM owner_applications WHERE status='PENDING') AS "ownerApplications",
                (SELECT count(*) FROM support_tickets WHERE status<>'RESOLVED') AS "supportTickets",
                (SELECT count(*) FROM account_deletion_requests WHERE status='PENDING') AS "deletionRequests",
                (SELECT count(*) FROM bookings WHERE status='APPROVED') AS "confirmedBookings",
                (SELECT count(*) FROM marketplace_refunds WHERE status='PENDING') AS "pendingRefunds"
                """);
    }
    @GetMapping("/admin/operations/{kind}")
    public List<Map<String,Object>> records(@AuthenticationPrincipal UUID user,@PathVariable String kind,
            @RequestParam(defaultValue="0") @Min(0) @Max(100000) int page) {
        access.admin(user);
        String sql=switch(kind) {
            case "bookings" -> """
                    SELECT bk.id,p.name AS title,bk.status,bk.booking_source AS source,bk.move_in_date AS date,
                      r.name||' / '||b.label||' / '||COALESCE(u.full_name,bk.resident_name)||' / Owner: '||o.display_name AS details
                    FROM bookings bk JOIN beds b ON b.id=bk.bed_id JOIN rooms r ON r.id=b.room_id
                    JOIN properties p ON p.id=r.property_id JOIN owner_profiles o ON o.id=p.owner_id
                    LEFT JOIN users u ON u.id=bk.tenant_user_id ORDER BY bk.created_at DESC,bk.id
                    """;
            case "payments" -> """
                    SELECT c.id,'Razorpay test checkout' AS title,c.status,c.amount,c.created_at AS date,
                      u.full_name||' / Booking: '||COALESCE(c.booking_id::text,'-')||' / Invoice: '||COALESCE(c.invoice_id::text,'-') AS details
                    FROM marketplace_checkouts c JOIN users u ON u.id=c.customer_id
                    UNION ALL SELECT po.id,'Stripe test order',po.status,po.amount,po.created_at,
                      u.full_name||' / Invoice: '||po.rent_invoice_id::text FROM payment_orders po JOIN users u ON u.id=po.payer_user_id WHERE po.gateway='STRIPE'
                    ORDER BY date DESC,id
                    """;
            case "refunds" -> "SELECT id,'Test refund' AS title,status,amount,created_at AS date,'Checkout: '||checkout_id::text||' / '||reason AS details FROM marketplace_refunds ORDER BY created_at DESC,id";
            case "settlements" -> "SELECT s.id,'Simulated weekly payout (no bank transfer)' AS title,s.status,s.amount,s.week_start AS date,o.display_name AS details FROM marketplace_settlements s JOIN owner_profiles o ON o.id=s.owner_id ORDER BY s.week_start DESC,s.id";
            case "audit" -> "SELECT id,action AS title,note,created_at AS date FROM admin_audit ORDER BY created_at DESC,id";
            default -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Unknown record category");
        };
        return jdbc.queryForList(sql+" LIMIT 50 OFFSET ?",page*50);
    }
    @GetMapping("/receipts")
    public List<Map<String,Object>> receipts(@AuthenticationPrincipal UUID user,@RequestParam(defaultValue="0") @Min(0) @Max(100000) int page) {
        return jdbc.queryForList(RECEIPTS+" ORDER BY \"recordedAt\" DESC,id LIMIT 50 OFFSET ?",user,user,user,user,user,user,page*50);
    }
    @GetMapping("/receipts/{kind}/{id}")
    public Map<String,Object> receipt(@AuthenticationPrincipal UUID user,@PathVariable String kind,@PathVariable UUID id) {
        return one("SELECT * FROM ("+RECEIPTS+") records WHERE kind=? AND id=?",user,user,user,user,user,user,kind,id);
    }
    private static final String RECEIPTS="""
            SELECT c.id,'PAYMENT' AS kind,c.amount,'INR' AS currency,c.gateway_payment_id AS reference,
              'VERIFIED' AS status,true AS "testMode",c.created_at AS "recordedAt",
              COALESCE(p.name,'Rent invoice '||i.invoice_number) AS description
            FROM marketplace_checkouts c LEFT JOIN bookings bk ON bk.id=c.booking_id
              LEFT JOIN beds b ON b.id=bk.bed_id LEFT JOIN rooms r ON r.id=b.room_id LEFT JOIN properties p ON p.id=r.property_id
              LEFT JOIN rent_invoices i ON i.id=c.invoice_id JOIN owner_profiles o ON o.id=COALESCE(p.owner_id,i.owner_id)
            WHERE c.status='PAID' AND c.gateway_payment_id IS NOT NULL AND (c.customer_id=? OR o.user_id=?)
            UNION ALL
            SELECT f.id,'REFUND',f.amount,'INR',f.gateway_refund_id,'PROCESSED',true,f.created_at,
              COALESCE(p.name,'Rent invoice '||i.invoice_number)
            FROM marketplace_refunds f JOIN marketplace_checkouts c ON c.id=f.checkout_id
              LEFT JOIN bookings bk ON bk.id=c.booking_id LEFT JOIN beds b ON b.id=bk.bed_id
              LEFT JOIN rooms r ON r.id=b.room_id LEFT JOIN properties p ON p.id=r.property_id
              LEFT JOIN rent_invoices i ON i.id=c.invoice_id JOIN owner_profiles o ON o.id=COALESCE(p.owner_id,i.owner_id)
            WHERE f.status='PROCESSED' AND f.gateway_refund_id IS NOT NULL AND (c.customer_id=? OR o.user_id=?)
            UNION ALL
            SELECT pt.id,'STRIPE',pt.amount,pt.currency,pt.gateway_payment_id,'VERIFIED',true,pt.created_at,'Rent invoice '||i.invoice_number
            FROM payment_transactions pt JOIN payment_orders po ON po.id=pt.payment_order_id
              JOIN rent_invoices i ON i.id=po.rent_invoice_id JOIN owner_profiles o ON o.id=po.owner_id
            WHERE pt.status='SUCCESS' AND po.gateway='STRIPE' AND (po.payer_user_id=? OR o.user_id=?)
            """;
}
