package com.pgconnect.payment.core;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.DayOfWeek;
import java.util.Map;
import java.util.UUID;

@Service
public class OwnerLedger {
    private final JdbcTemplate jdbc;
    public OwnerLedger(JdbcTemplate jdbc) { this.jdbc=jdbc; }
    private void lock(UUID owner) { jdbc.queryForObject("SELECT id FROM owner_profiles WHERE id=? FOR UPDATE",UUID.class,owner); }
    public void entry(UUID owner,UUID booking,String event,String kind,BigDecimal amount,boolean eligible) {
        lock(owner);
        jdbc.update("""
                INSERT INTO owner_ledger(owner_id,booking_id,event_key,kind,amount,eligible_at)
                VALUES (?,?,?,?,?,CASE WHEN ? THEN now() ELSE NULL END) ON CONFLICT(event_key) DO NOTHING
                """,owner,booking,event,kind,amount,eligible);
    }
    public void advance(UUID owner,UUID booking,UUID checkout,BigDecimal amount) {
        entry(owner,booking,"advance:"+checkout,"ADVANCE_RECEIVED",amount,false);
    }
    @Transactional
    public void rent(UUID owner,String payment,BigDecimal amount) {
        entry(owner,null,"rent:"+payment,"RENT_RECEIVED",amount,true);
        entry(owner,null,"commission:"+payment,"RENT_COMMISSION",
                amount.multiply(MarketplacePolicy.COMMISSION).setScale(2,RoundingMode.HALF_UP).negate(),true);
    }
    public void refund(UUID owner,UUID booking,UUID refund,BigDecimal amount) {
        entry(owner,booking,"refund:"+refund,"CUSTOMER_REFUND",amount.negate(),true);
        if (booking!=null && Boolean.TRUE.equals(jdbc.queryForObject("SELECT checked_in_at IS NULL FROM bookings WHERE id=?",Boolean.class,booking))) {
            entry(owner,booking,"refund-release:"+refund,"ADVANCE_REFUND_RELEASE",amount,true);
            entry(owner,booking,"refund-offset:"+refund,"ADVANCE_HOLD_OFFSET",amount.negate(),false);
        }
    }
    public void refundFailed(UUID owner,UUID booking,UUID refund,BigDecimal amount) {
        entry(owner,booking,"refund-failed:"+refund,"REFUND_FAILED_REVERSAL",amount,true);
        if (!jdbc.queryForList("SELECT id FROM owner_ledger WHERE event_key=?",UUID.class,"refund-release:"+refund).isEmpty()) {
            boolean checkedIn=Boolean.TRUE.equals(jdbc.queryForObject("SELECT checked_in_at IS NOT NULL FROM bookings WHERE id=?",Boolean.class,booking));
            entry(owner,booking,"release-failed:"+refund,"ADVANCE_REFUND_RELEASE_REVERSAL",amount.negate(),true);
            entry(owner,booking,"offset-failed:"+refund,"ADVANCE_HOLD_OFFSET_REVERSAL",amount,checkedIn);
        }
    }
    public Map<String,Object> statement(UUID owner) {
        Map<String,Object> result=jdbc.queryForMap("""
                SELECT COALESCE(sum(amount),0) AS balance,
                  COALESCE(sum(amount) FILTER(WHERE eligible_at<=now()),0) AS "availableBalance"
                FROM owner_ledger WHERE owner_id=?
                """,owner);
        BigDecimal available=(BigDecimal)result.get("availableBalance");
        result.put("reserve",available.max(BigDecimal.ZERO).min(MarketplacePolicy.RESERVE));
        result.put("payoutEligible",available.subtract(MarketplacePolicy.RESERVE).max(BigDecimal.ZERO));
        result.put("ownerDebt",available.negate().max(BigDecimal.ZERO));
        result.put("commissionPercent",5);
        result.put("testMode",true);
        result.put("entries",jdbc.queryForList("""
                SELECT kind,amount,eligible_at AS "eligibleAt",created_at AS "createdAt"
                FROM owner_ledger WHERE owner_id=? ORDER BY created_at DESC,id DESC LIMIT 100
                """,owner));
        result.put("settlements",jdbc.queryForList("""
                SELECT id,week_start AS "weekStart",amount,status FROM marketplace_settlements
                WHERE owner_id=? ORDER BY week_start DESC LIMIT 30
                """,owner));
        return result;
    }
    @Transactional
    public void simulateWeek(UUID owner,LocalDate week) {
        if (week.getDayOfWeek()!=DayOfWeek.MONDAY || week.isAfter(LocalDate.now(MarketplacePolicy.ZONE)))
            throw new IllegalArgumentException("Settlement week must start on a past or current Monday");
        var cutoff=week.atTime(9,0).atZone(MarketplacePolicy.ZONE).toOffsetDateTime();
        if (cutoff.isAfter(java.time.OffsetDateTime.now())) throw new IllegalArgumentException("Weekly settlement cutoff has not passed");
        lock(owner);
        if (!jdbc.queryForList("SELECT id FROM marketplace_settlements WHERE owner_id=? AND week_start=?",UUID.class,owner,week).isEmpty()) return;
        BigDecimal cutoffBalance=jdbc.queryForObject("""
                SELECT COALESCE(sum(amount),0) FROM owner_ledger WHERE owner_id=? AND eligible_at<=? AND created_at<=?
                """,BigDecimal.class,owner,cutoff,cutoff);
        BigDecimal available=(BigDecimal)statement(owner).get("availableBalance");
        BigDecimal amount=java.util.Objects.requireNonNull(cutoffBalance).min(available).subtract(MarketplacePolicy.RESERVE).max(BigDecimal.ZERO);
        if (amount.signum()==0) return;
        jdbc.update("INSERT INTO marketplace_settlements(owner_id,week_start,amount,status) VALUES (?,?,?,'TEST_SIMULATED')",owner,week,amount);
        entry(owner,null,"settlement:"+owner+":"+week,"TEST_SETTLEMENT",amount.negate(),true);
    }
}
