package com.pgconnect.payment.core;

import com.google.auth.oauth2.GoogleCredentials;
import com.google.firebase.FirebaseApp;
import com.google.firebase.FirebaseOptions;
import com.google.firebase.messaging.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import java.io.IOException;

@Configuration
@ConditionalOnProperty(name="operations.push.enabled",havingValue="true")
class PushConfiguration {
    @Bean
    FirebaseMessaging firebaseMessaging(@Value("${operations.push.project-id:}") String project) throws IOException {
        if (project.isBlank()) throw new IllegalStateException("Push messaging project ID must be configured");
        var options=FirebaseOptions.builder().setProjectId(project)
                .setCredentials(GoogleCredentials.getApplicationDefault())
                .setConnectTimeout(5000).setReadTimeout(10000).build();
        return FirebaseMessaging.getInstance(FirebaseApp.initializeApp(options,"pgconnect-push"));
    }
}

@Component
@ConditionalOnProperty(name="operations.jobs-enabled",havingValue="true",matchIfMissing=true)
public class OperationsJobs {
    private static final Logger LOG=LoggerFactory.getLogger(OperationsJobs.class);
    private final JdbcTemplate jdbc;
    private final ObjectProvider<FirebaseMessaging> messaging;
    private final TransactionTemplate tx;
    public OperationsJobs(JdbcTemplate jdbc,ObjectProvider<FirebaseMessaging> messaging,PlatformTransactionManager manager) {
        this.jdbc=jdbc; this.messaging=messaging; this.tx=new TransactionTemplate(manager);
    }
    @Scheduled(fixedDelay=3600000,initialDelay=15000)
    @Transactional
    public void reminders() {
        // Daily event keys make restarts and multiple scheduler instances idempotent.
        jdbc.update("""
                INSERT INTO notifications(user_id,event_key,kind,title,body,resource_id)
                SELECT i.tenant_user_id,'rent:'||i.id||':'||(now() AT TIME ZONE 'Asia/Kolkata')::date,
                  'RENT','Rent reminder',
                  CASE WHEN i.due_date<(now() AT TIME ZONE 'Asia/Kolkata')::date THEN 'Your rent invoice is overdue.'
                  ELSE 'Your rent invoice is due soon.' END||' Open Invoices to see the balance and due date.',i.id
                FROM rent_invoices i JOIN users u ON u.id=i.tenant_user_id AND u.deleted_at IS NULL
                WHERE i.status IN ('UNPAID','PARTIALLY_PAID') AND i.amount_paid<i.total_amount
                  AND i.due_date<=(now() AT TIME ZONE 'Asia/Kolkata')::date+3
                ON CONFLICT(user_id,event_key) DO NOTHING
                """);
    }
    @Scheduled(fixedDelay=30000,initialDelay=30000)
    public void push() {
        FirebaseMessaging sender=messaging.getIfAvailable();
        if (sender==null) return;
        jdbc.update("""
                INSERT INTO push_deliveries(notification_id,device_id)
                SELECT n.id,d.id FROM notifications n JOIN push_devices d ON d.user_id=n.user_id
                JOIN users u ON u.id=n.user_id AND u.deleted_at IS NULL
                WHERE n.read_at IS NULL AND n.created_at>now()-interval '7 days'
                  AND d.updated_at>now()-interval '60 days'
                ON CONFLICT DO NOTHING
                """);
        for (int i=0;i<100;i++) {
            boolean processed=Boolean.TRUE.equals(tx.execute(status->{
                var rows=jdbc.queryForList("""
                        SELECT pd.notification_id,pd.device_id,d.token FROM push_deliveries pd
                        JOIN notifications n ON n.id=pd.notification_id JOIN push_devices d ON d.id=pd.device_id AND d.user_id=n.user_id
                        JOIN users u ON u.id=n.user_id AND u.deleted_at IS NULL
                        WHERE pd.status='PENDING' AND pd.next_attempt_at<=now() AND pd.attempts<5 AND n.read_at IS NULL
                        ORDER BY pd.next_attempt_at LIMIT 1 FOR UPDATE OF pd,d SKIP LOCKED
                        """);
                if (rows.isEmpty()) return false;
                var row=rows.get(0);
                try {
                    // Lock-screen text contains no booking, payment or support details.
                    sender.send(com.google.firebase.messaging.Message.builder().setToken(row.get("token").toString())
                            .setNotification(Notification.builder().setTitle("PG Connect update").setBody("Open your inbox to view an update.").build())
                            .putData("notificationId",row.get("notification_id").toString()).build());
                    jdbc.update("UPDATE push_deliveries SET status='SENT',attempts=attempts+1,error_code=NULL WHERE notification_id=? AND device_id=?",
                            row.get("notification_id"),row.get("device_id"));
                } catch (FirebaseMessagingException e) {
                    String code=e.getMessagingErrorCode()==null ? "UNKNOWN":e.getMessagingErrorCode().name();
                    LOG.warn("Push delivery failed for notification {}: {}",row.get("notification_id"),code);
                    if (e.getMessagingErrorCode()==MessagingErrorCode.UNREGISTERED) {
                        jdbc.update("DELETE FROM push_devices WHERE id=?",row.get("device_id"));
                    } else {
                        jdbc.update("""
                                UPDATE push_deliveries SET attempts=attempts+1,status=CASE WHEN attempts>=4 THEN 'FAILED' ELSE 'PENDING' END,
                                  next_attempt_at=now()+interval '5 minutes',error_code=? WHERE notification_id=? AND device_id=?
                                """,code,row.get("notification_id"),row.get("device_id"));
                    }
                }
                return true;
            }));
            if (!processed) break;
        }
    }
}
