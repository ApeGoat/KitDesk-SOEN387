package com.kitdesk.service;

import com.kitdesk.config.CorrelationIdFilter;
import com.kitdesk.domain.Notification;
import com.kitdesk.domain.RetrySchedule;
import com.kitdesk.repository.NotificationRepository;
import com.kitdesk.service.EmailSender.Accepted;
import com.kitdesk.service.EmailSender.Failed;
import com.kitdesk.service.EmailSender.OutgoingEmail;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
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
 * </ul>
 * The send happens while the row is locked, so the transaction (and one database connection) is
 * held for at most the timeout. With one email at a time that's a fair price for the simple
 * guarantee that nobody else touches the row meanwhile.
 */
@Service
public class OutboxWorker {

    private static final Logger log = LoggerFactory.getLogger(OutboxWorker.class);

    /** What one run did. */
    public record Run(int sent, int retryLater, int failed) {
        public int total() {
            return sent + retryLater + failed;
        }
    }

    private enum Outcome { SENT, RETRY_LATER, FAILED }

    private final NotificationRepository notifications;
    private final EmailSender sender;
    private final RetrySchedule schedule;
    private final int batchSize;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final AtomicBoolean warnedNotConfigured = new AtomicBoolean();

    public OutboxWorker(NotificationRepository notifications, EmailSender sender,
                        @Value("${kitdesk.outbox.max-attempts:6}") int maxAttempts,
                        @Value("${kitdesk.outbox.first-retry-delay:PT1M}") Duration firstRetryDelay,
                        @Value("${kitdesk.outbox.batch-size:20}") int batchSize,
                        PlatformTransactionManager transactions, Clock clock) {
        this.notifications = notifications;
        this.sender = sender;
        this.schedule = new RetrySchedule(maxAttempts, firstRetryDelay);
        this.batchSize = batchSize;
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
            return new Run(0, 0, 0);
        }
        int sent = 0;
        int retryLater = 0;
        int failed = 0;
        // Only emails due when the run started: one that fails during this run waits for a later
        // run, so a run tries each email at most once.
        Instant runStart = clock.instant();
        for (int i = 0; i < batchSize; i++) {
            Outcome outcome;
            try {
                outcome = tx.execute(status -> sendNext(runStart));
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
            }
        }
        return new Run(sent, retryLater, failed);
    }

    /** One email, inside the caller's transaction. Null if none is due. */
    private Outcome sendNext(Instant dueBy) {
        Notification n = notifications.lockNextDue(dueBy).orElse(null);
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
            EmailSender.Result result = sender.send(
                    new OutgoingEmail(n.getPublicId(), n.getRecipient(), n.getSubject(), n.getBody()));
            return record(n, result);
        } finally {
            if (previous != null) {
                MDC.put(CorrelationIdFilter.MDC_KEY, previous);
            } else {
                MDC.remove(CorrelationIdFilter.MDC_KEY);
            }
        }
    }

    private Outcome record(Notification n, EmailSender.Result result) {
        Instant now = clock.instant();
        if (result instanceof Accepted accepted) {
            n.markSent(accepted.providerId(), now);
            notifications.saveAndFlush(n);
            log.info("Sent {} email {} (attempt {}), provider id {}", n.getType(), n.getPublicId(),
                    n.getAttemptCount(), accepted.providerId());
            return Outcome.SENT;
        }
        Failed f = (Failed) result;
        boolean gaveUp = n.recordFailure(f.error(), f.permanent(), schedule, now);
        notifications.saveAndFlush(n);
        if (gaveUp) {
            log.error("Email {} FAILED after {} attempt(s){}: {}. Waiting for staff follow-up.", n.getPublicId(),
                    n.getAttemptCount(), f.permanent() ? " (permanent error)" : "", f.error());
            return Outcome.FAILED;
        }
        log.warn("Email {} attempt {} of {} failed: {}. Next try at {}", n.getPublicId(), n.getAttemptCount(),
                schedule.maxAttempts(), f.error(), n.getNextAttemptAt());
        return Outcome.RETRY_LATER;
    }
}
