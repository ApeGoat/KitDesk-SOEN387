package com.kitdesk.domain;

/**
 * Kinds of email the contract lists. Kit Desk sends CONFIRMATION (booked) and CANCELLATION
 * (cancelled, by the student or the desk) today; the three reminders are in the contract but no
 * job queues them yet.
 */
public enum NotificationType {
    CONFIRMATION,
    CANCELLATION,
    PICKUP_REMINDER,
    RETURN_REMINDER,
    OVERDUE_REMINDER
}
