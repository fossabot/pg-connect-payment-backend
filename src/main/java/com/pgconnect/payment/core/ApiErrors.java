package com.pgconnect.payment.core;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import jakarta.validation.ConstraintViolationException;
import java.util.NoSuchElementException;

@RestControllerAdvice
public class ApiErrors {
    @ExceptionHandler(org.springframework.web.client.RestClientException.class)
    ProblemDetail gatewayUnavailable(org.springframework.web.client.RestClientException ex) {
        org.slf4j.LoggerFactory.getLogger(ApiErrors.class).warn("Payment gateway request failed: {}",ex.getClass().getSimpleName());
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_GATEWAY,
                "Payment gateway unavailable. Your saved checkout or refund will be reconciled; check its status before retrying.");
    }
    @ExceptionHandler(org.springframework.web.server.ResponseStatusException.class)
    ProblemDetail status(org.springframework.web.server.ResponseStatusException ex) {
        return ProblemDetail.forStatusAndDetail(ex.getStatusCode(),ex.getReason());
    }
    @ExceptionHandler(BookingController.PricingChangedConflict.class)
    ProblemDetail pricingChanged(BookingController.PricingChangedConflict ex) {
        ProblemDetail problem=ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT,ex.getMessage());
        problem.setProperty("code","PRICING_CHANGED");
        return problem;
    }

    @ExceptionHandler(BookingController.ActiveBookingConflict.class)
    ProblemDetail activeBookingConflict(BookingController.ActiveBookingConflict ex) {
        ProblemDetail problem=ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT,ex.getMessage());
        problem.setProperty("code","ACTIVE_BOOKING_EXISTS");
        return problem;
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    ProblemDetail conflict(DataIntegrityViolationException ex) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, "The request conflicts with existing data");
    }
    @ExceptionHandler(NoSuchElementException.class)
    ProblemDetail notFound(NoSuchElementException ex) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, "Resource not found");
    }
    @ExceptionHandler(SecurityException.class)
    ProblemDetail forbidden(SecurityException ex) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.FORBIDDEN, "Access denied");
    }
    @ExceptionHandler(ConstraintViolationException.class)
    ProblemDetail validation(ConstraintViolationException ex) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "Invalid request parameters");
    }
    @ExceptionHandler({IllegalArgumentException.class, IllegalStateException.class, ArithmeticException.class})
    ProblemDetail invalid(RuntimeException ex) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, ex.getMessage());
    }
}
