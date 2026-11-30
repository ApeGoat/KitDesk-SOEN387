package com.kitdesk.domain;

/**
 * Thrown when a request would break a rule. {@code code} is the contract's error code (e.g.
 * UNIT_UNAVAILABLE); the interface layer maps it to an HTTP status (see the service layer's
 * {@code ErrorCatalog}). Entities throw it for their own rules (including the per-day category
 * count in {@code Reservation.checkCategoryLimit}, fed by the service); the service layer throws
 * it for the other rules that look across many records (subscription, overdue gear) and for
 * access checks.
 */
public class DomainRuleViolation extends RuntimeException {

    public static final String INVALID_REQUEST = "INVALID_REQUEST";
    public static final String UNIT_UNAVAILABLE = "UNIT_UNAVAILABLE";
    public static final String INVALID_RESERVATION_STATE = "INVALID_RESERVATION_STATE";
    public static final String CATEGORY_LIMIT_REACHED = "CATEGORY_LIMIT_REACHED";
    public static final String NOTIFICATION_NOT_RETRYABLE = "NOTIFICATION_NOT_RETRYABLE";

    private final String code;

    public DomainRuleViolation(String code, String message) {
        super(message);
        this.code = code;
    }

    public String getCode() {
        return code;
    }
}
