package com.pgconnect.payment.core;

import com.pgconnect.payment.gateway.RazorpayClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import java.time.LocalDate;
import java.util.UUID;

@Component
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(name="marketplace.jobs-enabled",havingValue="true",matchIfMissing=true)
public class MarketplaceJobs {
    private static final Logger LOG=LoggerFactory.getLogger(MarketplaceJobs.class);
    private final JdbcTemplate jdbc;
    private final MarketplaceService service;
    private final RazorpayClient gateway;
    private final OwnerLedger ledger;
    public MarketplaceJobs(JdbcTemplate jdbc,MarketplaceService service,RazorpayClient gateway,OwnerLedger ledger) {
        this.jdbc=jdbc; this.service=service; this.gateway=gateway; this.ledger=ledger;
    }
    @Scheduled(fixedDelay=30000,initialDelay=30000)
    public void reconcile() {
        MarketplaceService.expireHolds(jdbc);
        if (!gateway.enabled()) return;
        for (UUID id:jdbc.queryForList("""
                SELECT id FROM marketplace_checkouts WHERE status<>'PAID' AND created_at>now()-interval '7 days'
                ORDER BY last_reconciled_at NULLS FIRST,created_at LIMIT 100
                """,UUID.class)) {
            try { service.reconcile(id); }
            catch (RuntimeException e) { LOG.error("Test checkout reconciliation failed for {}",id,e); }
        }
        for (UUID id:jdbc.queryForList("SELECT id FROM marketplace_refunds WHERE status='PENDING' ORDER BY created_at LIMIT 100",UUID.class)) {
            try { service.processRefund(id); }
            catch (RuntimeException e) { LOG.error("Test refund reconciliation failed for {}",id,e); }
        }
    }
    @Scheduled(cron="0 0 9 * * MON",zone="Asia/Kolkata")
    public void weekly() {
        if (!gateway.enabled()) return;
        for (UUID owner:jdbc.queryForList("SELECT id FROM owner_profiles",UUID.class)) {
            try { ledger.simulateWeek(owner,LocalDate.now(MarketplacePolicy.ZONE)); }
            catch (RuntimeException e) { LOG.error("Test settlement failed for owner {}",owner,e); }
        }
    }
}
