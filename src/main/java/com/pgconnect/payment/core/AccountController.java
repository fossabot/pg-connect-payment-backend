package com.pgconnect.payment.core;

import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.Parameter;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.validation.annotation.Validated;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Max;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1")
@SecurityRequirement(name="bearerAuth")
@Validated
public class AccountController {
    private final JdbcTemplate jdbc;
    private final Access access;
    private final ObjectProvider<FirebaseIdentity> firebase;
    public AccountController(JdbcTemplate jdbc, Access access, ObjectProvider<FirebaseIdentity> firebase) {
        this.jdbc=jdbc; this.access=access; this.firebase=firebase;
    }
    public record Application(@NotBlank @Size(max=150) String displayName) {}
    public record Profile(@NotBlank @Size(max=150) String fullName) {}

    @GetMapping("/me")
    public Map<String,Object> me(@AuthenticationPrincipal UUID user) {
        return jdbc.queryForMap("""
                SELECT u.id,u.full_name AS "fullName",u.phone_number AS phone,u.is_admin AS "isAdmin",
                  o.id AS "ownerId",a.status AS "ownerApplicationStatus"
                FROM users u LEFT JOIN owner_profiles o ON o.user_id=u.id
                LEFT JOIN owner_applications a ON a.user_id=u.id WHERE u.id=?
                """, user);
    }
    @PutMapping("/me")
    public void updateProfile(@AuthenticationPrincipal UUID user, @Valid @RequestBody Profile profile) {
        Access.found(jdbc.update("UPDATE users SET full_name=? WHERE id=?", profile.fullName(), user));
    }
    @PostMapping("/auth/logout")
    public void logout(@Parameter(hidden=true) @RequestHeader("Authorization") String header, @AuthenticationPrincipal UUID user) {
        FirebaseIdentity identity=firebase.getIfAvailable();
        if (identity != null) {
            String uid=jdbc.queryForObject("SELECT firebase_uid FROM users WHERE id=?",String.class,user);
            if (uid==null) throw new ResponseStatusException(HttpStatus.FORBIDDEN,"Firebase account required");
            identity.revoke(uid);
        } else {
            jdbc.update("DELETE FROM auth_sessions WHERE token_hash=? AND user_id=?", Tokens.hash(header.substring(7)), user);
        }
        jdbc.update("DELETE FROM push_devices WHERE user_id=?",user);
    }
    @PostMapping("/owner-applications")
    public Map<String,Object> apply(@AuthenticationPrincipal UUID user, @Valid @RequestBody Application body) {
        List<Map<String,Object>> rows = jdbc.queryForList("""
                INSERT INTO owner_applications(user_id,display_name) VALUES (?,?)
                ON CONFLICT(user_id) DO UPDATE SET display_name=EXCLUDED.display_name,status='PENDING',updated_at=now()
                WHERE owner_applications.status='REJECTED' RETURNING id,status
                """, user, body.displayName());
        if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.CONFLICT, "Application already pending or approved");
        return rows.get(0);
    }
    @GetMapping("/admin/owner-applications")
    public List<Map<String,Object>> applications(@AuthenticationPrincipal UUID user,
            @RequestParam(defaultValue="0") @Min(0) @Max(100000) int page) {
        access.admin(user);
        return jdbc.queryForList("""
                SELECT a.id,a.user_id AS "userId",u.full_name AS "fullName",u.phone_number AS phone,
                  a.display_name AS "displayName",a.status,a.created_at AS "createdAt"
                FROM owner_applications a JOIN users u ON u.id=a.user_id
                WHERE a.status='PENDING' AND u.deleted_at IS NULL ORDER BY a.created_at,a.id LIMIT 50 OFFSET ?
                """,page*50);
    }
    @PostMapping("/admin/owner-applications/{id}/approve")
    @Transactional
    public void approve(@AuthenticationPrincipal UUID user, @PathVariable UUID id) {
        access.admin(user);
        List<Map<String,Object>> rows = jdbc.queryForList("""
                SELECT a.user_id,a.display_name FROM owner_applications a JOIN users u ON u.id=a.user_id
                WHERE a.id=? AND a.status='PENDING' AND u.deleted_at IS NULL FOR UPDATE OF u,a
                """, id);
        if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Pending application not found");
        Map<String,Object> row=rows.get(0);
        jdbc.update("INSERT INTO owner_profiles(user_id,display_name) VALUES (?,?)",row.get("user_id"),row.get("display_name"));
        jdbc.update("UPDATE owner_applications SET status='APPROVED',updated_at=now() WHERE id=?",id);
        jdbc.update("INSERT INTO admin_audit(admin_id,action,resource_id,note) VALUES (?,'OWNER_APPROVED',?,'Owner application approved')",user,id);
    }
    @PostMapping("/admin/owner-applications/{id}/reject")
    @Transactional
    public void reject(@AuthenticationPrincipal UUID user, @PathVariable UUID id) {
        access.admin(user);
        Access.found(jdbc.update("UPDATE owner_applications SET status='REJECTED',updated_at=now() WHERE id=? AND status='PENDING'",id));
        jdbc.update("INSERT INTO admin_audit(admin_id,action,resource_id,note) VALUES (?,'OWNER_REJECTED',?,'Owner application rejected')",user,id);
    }
}
