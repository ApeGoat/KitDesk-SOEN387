package com.kitdesk.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.Objects;

/**
 * One email in the outbox. It is written in the same transaction as the booking change that
 * caused it, and sent later by the worker.
 *
 * <p>This class owns the email's own rules (§5.5): which status changes are allowed, and what a
 * failed attempt means (try again later, with a growing wait, or give up). Talking to Resend,
 * picking which rows are due and the staff-only check are the service layer's job.
 *
 * <p>The subject and text are fixed when the email is queued, so every retry sends exactly the
 * same email under the same idempotency key ({@link #getPublicId()}).
 */
@Entity
@Table(name = "notifications")
public class Notification {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "public_id", nullable = false, unique = true, updatable = false)
    private String publicId;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "reservation_id", nullable = false, updatable = false)
    private Reservation reservation;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, updatable = false)
    private NotificationType type;

    @Column(nullable = false, updatable = false)
    private String recipient;

    @Column(nullable = false, updatable = false)
    private String subject;

    @Column(nullable = false, updatable = false)
    private String body;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private NotificationStatus status;

    @Column(name = "attempt_count", nullable = false)
    private int attemptCount;

    @Column(name = "next_attempt_at", nullable = false)
    private Instant nextAttemptAt;

    @Column(name = "last_attempt_at")
    private Instant lastAttemptAt;

    @Column(name = "last_error")
    private String lastError;

    @Column(name = "provider_id")
    private String providerId;

    @Column(name = "sent_at")
    private Instant sentAt;

    @Column(name = "correlation_id", updatable = false)
    private String correlationId;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    protected Notification() {
        // for JPA
    }

    /** A new PENDING email, due right away. */
    public static Notification queue(Reservation reservation, NotificationType type, String recipient,
                                     String subject, String body, String correlationId, Instant now) {
        Notification n = new Notification();
        n.publicId = PublicIds.newId("ntf");
        n.reservation = Objects.requireNonNull(reservation, "reservation");
        n.type = Objects.requireNonNull(type, "type");
        n.recipient = Objects.requireNonNull(recipient, "recipient");
        n.subject = Objects.requireNonNull(subject, "subject");
        n.body = Objects.requireNonNull(body, "body");
        n.correlationId = correlationId;
        n.status = NotificationStatus.PENDING;
        n.attemptCount = 0;
        n.nextAttemptAt = now;
        n.createdAt = now;
        return n;
    }

    /** Resend accepted the email. */
    public void markSent(String providerId, Instant now) {
        requirePending("mark as sent");
        this.attemptCount++;
        this.lastAttemptAt = now;
        this.status = NotificationStatus.SENT;
        this.providerId = providerId;
        this.sentAt = now;
        this.lastError = null;
    }

    /**
     * An attempt failed. A permanent failure (one a retry can't fix, like an address Resend
     * refuses) or the last allowed attempt makes the email FAILED, for staff to follow up. Any
     * other failure leaves it PENDING and pushes the next attempt back (1, 2, 4... minutes).
     * The booking itself is never touched: an email problem doesn't undo a booking.
     *
     * @return true if the email is now FAILED
     */
    public boolean recordFailure(String error, boolean permanent, RetrySchedule schedule, Instant now) {
        return recordFailure(error, permanent, schedule, now, now);
    }

    /**
     * Same, with the wait counted from {@code waitFrom} instead of the moment of failure. The
     * worker passes the start of its run, so "retry in 5 s" lands exactly on a later run
     * instead of just missing it.
     */
    public boolean recordFailure(String error, boolean permanent, RetrySchedule schedule, Instant attemptedAt,
                                 Instant waitFrom) {
        requirePending("record a failed attempt for");
        this.attemptCount++;
        this.lastAttemptAt = attemptedAt;
        this.lastError = error;
        if (permanent || attemptCount >= schedule.maxAttempts()) {
            this.status = NotificationStatus.FAILED;
            return true;
        }
        this.nextAttemptAt = waitFrom.plus(schedule.delayAfter(attemptCount));
        return false;
    }

    /**
     * Staff ask for another try of a FAILED email (the "human step"). It goes back to PENDING,
     * due now, with a fresh set of attempts; the last error stays visible until the next attempt.
     * Only a FAILED email can be retried: retrying a PENDING or SENT one could send it twice.
     *
     * @throws DomainRuleViolation NOTIFICATION_NOT_RETRYABLE if it isn't FAILED
     */
    public void retryByStaff(Instant now) {
        if (status != NotificationStatus.FAILED) {
            throw new DomainRuleViolation(DomainRuleViolation.NOTIFICATION_NOT_RETRYABLE,
                    "Notification " + publicId + " is " + status + ". Only a FAILED notification can be retried.");
        }
        this.status = NotificationStatus.PENDING;
        this.attemptCount = 0;
        this.nextAttemptAt = now;
    }

    public boolean isDue(Instant now) {
        return status == NotificationStatus.PENDING && !nextAttemptAt.isAfter(now);
    }

    private void requirePending(String action) {
        if (status != NotificationStatus.PENDING) {
            throw new IllegalStateException("Can't " + action + " notification " + publicId + ": it is " + status);
        }
    }

    public Long getId() { return id; }
    public String getPublicId() { return publicId; }
    public Reservation getReservation() { return reservation; }
    public NotificationType getType() { return type; }
    public String getRecipient() { return recipient; }
    public String getSubject() { return subject; }
    public String getBody() { return body; }
    public NotificationStatus getStatus() { return status; }
    public int getAttemptCount() { return attemptCount; }
    public Instant getNextAttemptAt() { return nextAttemptAt; }
    public Instant getLastAttemptAt() { return lastAttemptAt; }
    public String getLastError() { return lastError; }
    public String getProviderId() { return providerId; }
    public Instant getSentAt() { return sentAt; }
    public String getCorrelationId() { return correlationId; }
    public Instant getCreatedAt() { return createdAt; }
}
