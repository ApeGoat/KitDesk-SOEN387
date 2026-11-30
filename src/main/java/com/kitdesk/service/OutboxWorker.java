package com.kitdesk.service;

import com.kitdesk.config.CorrelationIdFilter;
import com.kitdesk.domain.Notification;
import com.kitdesk.domain.RetrySchedule;
import com.kitdesk.repository.NotificationRepository;
import com.kitdesk.service.EmailSender.Accepted;
import com.kitdesk.service.EmailSender.Failed;
import com.kitdesk.service.EmailSender.FailureKind;
import com.kitdesk.service.EmailSender.OutgoingEmail;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The background worker that sends the outbox (every 5 seconds by default).
 *
 * <p>Each email is one transaction: lock the oldest due PENDING row (skipping rows another worker
 * holds), send it, record the result, commit. So:
 * <ul>
 *   <li><b>Two workers never send the same email at once</b>: the row lock with SKIP LOCKED.</li>
 *   <li><b>A retry never sends twice</b>: every attempt carries the email's id as Resend's
 *       idempotency key. If the app dies after Resend accepted the email but before the commit,
 *       the row is still PENDING and is sent again with the same key, and Resend answers with the
 *       first email instead of sending a second one.</li>
 *   <li><b>A slow provider can't hang the worker</b>: each attempt has a timeout (5 s), and a failed
 *       attempt waits longer before the next one (1, 2, 4, 8, 16 min; 6 attempts).</li>
 *   <li><b>When it ultimately fails</b>, the email is FAILED and shows up in the staff list
 *       ({@code GET /notifications}), where staff follow up and can retry it. The booking stays as
 *       it is.</li>
 *   <li><b>When the provider refuses us, not the email</b> (bad API key, unverified sender, quota
 *       used up), the worker stops calling it for a while ({@code pause-after-refusal}, 1 min), like
 *       a circuit breaker: no email loses an attempt or turns FAILED over a setup problem, and once
 *       it's fixed the queue drains on its own.</li>
 * </ul>
 * The send happens while the row is locked, so the transaction (and one database connection) is
 * held for at most the timeout. With one email at a time that's a fair price for the simple
 * guarantee that nobody else touches the row meanwhile.
 */
@Service
public class OutboxWorker {

    private static final Logger log = LoggerFactory.getLogger(OutboxWorker.class);

    /** What one run did. {@code paused} is true if the provider refused our setup and the run stopped. */
    public record Run(int sent, int retryLater, int failed, boolean paused) {
        public int total() {
            return sent + retryLater + failed;
        }
    }

    private enum Outcome { SENT, RETRY_LATER, FAILED, PROVIDER_REFUSED }

    private final NotificationRepository notifications;
    private final EmailSender sender;
    private final RetrySchedule schedule;
    private final int batchSize;
    private final Duration pauseAfterRefusal;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final AtomicBoolean warnedNotConfigured = new AtomicBoolean();
    /** While set and in the future, runs do nothing: the provider refused our key, sender or quota. */
    private final AtomicReference<Instant> pausedUntil = new AtomicReference<>();
    /** The last refusal logged at ERROR, so a long outage logs once, not every minute. */
    private final AtomicReference<String> lastRefusal = new AtomicReference<>();

    public OutboxWorker(NotificationRepository notifications, EmailSender sender,
                        @Value("${kitdesk.outbox.max-attempts:6}") int maxAttempts,
                        @Value("${kitdesk.outbox.first-retry-delay:PT1M}") Duration firstRetryDelay,
                        @Value("${kitdesk.outbox.batch-size:20}") int batchSize,
                        @Value("${kitdesk.outbox.pause-after-refusal:PT1M}") Duration pauseAfterRefusal,
                        PlatformTransactionManager transactions, Clock clock) {
        this.notifications = notifications;
        this.sender = sender;
        this.schedule = new RetrySchedule(maxAttempts, firstRetryDelay);
        this.batchSize = batchSize;
        this.pauseAfterRefusal = pauseAfterRefusal;
        this.tx = new TransactionTemplate(transactions);
        this.clock = clock;
    }

    /** Sends up to one batch of due emails. Also called directly by the tests. */
    @Scheduled(cron = "${kitdesk.outbox.cron:*/5 * * * * *}")
    public Run sendDue() {
        if (!sender.isConfigured()) {
            if (warnedNotConfigured.compareAndSet(false, true)) {
                log.warn("No email provider is configured (RESEND_API_KEY is empty): emails stay PENDING until one is");
            }
            return new Run(0, 0, 0, false);
        }
        // Only emails due when the run started, each at most once per run (see lockNextDue). Waits
        // are counted from here too, so "retry in 5 s" is picked up by the run 5 s later.
        Instant runStart = clock.instant();
        Instant pause = pausedUntil.get();
        if (pause != null && runStart.isBefore(pause)) {
            return new Run(0, 0, 0, true);
        }
        int sent = 0;
        int retryLater = 0;
        int failed = 0;
        for (int i = 0; i < batchSize; i++) {
            Outcome outcome;
            try {
                outcome = tx.execute(status -> sendNext(runStart, status));
            } catch (RuntimeException e) {
                // A database problem: stop this run, the next one tries again. The email is untouched.
                log.warn("Outbox run stopped early: {}", e.toString());
                break;
            }
            if (outcome == null) {
                break;   // nothing due
            }
            switch (outcome) {
                case SENT -> sent++;
                case RETRY_LATER -> retryLater++;
                case FAILED -> failed++;
                case PROVIDER_REFUSED -> {
                    pausedUntil.set(clock.instant().plus(pauseAfterRefusal));
                    return new Run(sent, retryLater, failed, true);
                }
            }
        }
        pausedUntil.set(null);
        if (sent > 0 && lastRefusal.getAndSet(null) != null) {
            log.info("The email provider accepts our emails again: the outbox is running");
        }
        return new Run(sent, retryLater, failed, false);
    }

    /** One email, inside the caller's transaction. Null if none is due. */
    private Outcome sendNext(Instant runStart, TransactionStatus status) {
        Notification n = notifications.lockNextDue(runStart).orElse(null);
        if (n == null) {
            return null;
        }
        // Log under the correlation id of the request that queued the email, so the booking and
        // its email can be followed with one id.
        String previous = MDC.get(CorrelationIdFilter.MDC_KEY);
        if (n.getCorrelationId() != null) {
            MDC.put(CorrelationIdFilter.MDC_KEY, n.getCorrelationId());
        }
        try {
            Outcome outcome = record(n, send(n), runStart);
            if (outcome == Outcome.PROVIDER_REFUSED) {
                // Not this email's fault: undo nothing, count nothing. It stays PENDING as it was.
                status.setRollbackOnly();
            }
            return outcome;
        } finally {
            if (previous != null) {
                MDC.put(CorrelationIdFilter.MDC_KEY, previous);
            } else {
                MDC.remove(CorrelationIdFilter.MDC_KEY);
            }
        }
    }

    /**
     * Calls the provider. A sender is not supposed to throw, but if it does (a bug, a bad header
     * value), that counts as a failed attempt of this email: it is retried and finally FAILED like
     * any other, instead of rolling back, staying first in line and blocking every email behind it.
     */
    private EmailSender.Result send(Notification n) {
        try {
            return sender.send(new OutgoingEmail(n.getPublicId(), n.getRecipient(), n.getSubject(), n.getBody()));
        } catch (RuntimeException e) {
            return new Failed("Unexpected error while sending: " + e, FailureKind.RETRY);
        }
    }

    private Outcome record(Notification n, EmailSender.Result result, Instant runStart) {
        Instant now = clock.instant();
        if (result instanceof Accepted accepted) {
            n.markSent(accepted.providerId(), now);
            notifications.saveAndFlush(n);
            log.info("Sent {} email {} (attempt {}), provider id {}", n.getType(), n.getPublicId(),
                    n.getAttemptCount(), accepted.providerId());
            return Outcome.SENT;
        }
        Failed f = (Failed) result;
        if (f.kind() == FailureKind.PROVIDER_REFUSED) {
            if (!f.error().equals(lastRefusal.getAndSet(f.error()))) {
                log.error("The email provider refused our setup ({}). Emails stay PENDING, attempts unchanged; "
                        + "the outbox tries again every {}. Fix RESEND_API_KEY / RESEND_FROM / "
                        + "RESEND_REDIRECT_TO, or wait for the quota to reset.", f.error(), pauseAfterRefusal);
            }
            return Outcome.PROVIDER_REFUSED;
        }
        boolean permanent = f.kind() == FailureKind.PERMANENT;
        boolean gaveUp = n.recordFailure(f.error(), permanent, schedule, now, runStart);
        notifications.saveAndFlush(n);
        if (gaveUp) {
            log.error("Email {} FAILED after {} attempt(s){}: {}. Waiting for staff follow-up.", n.getPublicId(),
                    n.getAttemptCount(), permanent ? " (permanent error)" : "", f.error());
            return Outcome.FAILED;
        }
        log.warn("Email {} attempt {} of {} failed: {}. Next try at {}", n.getPublicId(), n.getAttemptCount(),
                schedule.maxAttempts(), f.error(), n.getNextAttemptAt());
        return Outcome.RETRY_LATER;
    }
}
