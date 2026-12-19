package com.pgconnect.payment.core;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;

@Component
public class MarketplacePolicy {
    public static final ZoneId ZONE=ZoneId.of("Asia/Kolkata");
    public static final BigDecimal COMMISSION=new BigDecimal("0.05");
    public static final BigDecimal RESERVE=new BigDecimal("1000.00");
    private final boolean instantEnabled;
    public MarketplacePolicy(@Value("${marketplace.instant-enabled:false}") boolean instantEnabled) {
        this.instantEnabled=instantEnabled;
    }
    public boolean instantEnabled() { return instantEnabled; }
    public void requireInstant() {
        if (!instantEnabled) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"Instant booking is not enabled");
    }
    public void checkMoveIn(LocalDate date) {
        LocalDate today=LocalDate.now(ZONE);
        if (date == null || date.isBefore(today) || date.isAfter(today.plusDays(7)))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Choose a move-in date from today through the next 7 days");
    }
}
