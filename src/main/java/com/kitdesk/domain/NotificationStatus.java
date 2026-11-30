package com.kitdesk.domain;

/**
 * PENDING: waiting to be sent (first try or a retry). SENT: Resend accepted it. FAILED: gave up
 * (a permanent error, or every attempt used); waits for staff, who can put it back to PENDING.
 */
public enum NotificationStatus {
    PENDING,
    SENT,
    FAILED
}
