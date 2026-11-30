package com.kitdesk.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

/** The outbox email's own rules: status changes, retry waits, giving up, the staff retry. */
class NotificationTest {

    static final Instant NOW = Instant.parse("2026-11-30T15:00:00Z");
    static final RetrySchedule SIX_TRIES = new RetrySchedule(6, Duration.ofMinutes(1));

    static Notification queued() {
        return Notification.queue(Mockito.mock(Reservation.class), NotificationType.CONFIRMATION,
                "alice@kitdesk.test", "Booked", "Text", null, NOW);
    }

    @Test
    void aNewEmailIsPendingAndDueAtOnce() {
        Notification n = queued();
        assertThat(n.getStatus()).isEqualTo(NotificationStatus.PENDING);
        assertThat(n.getAttemptCount()).isZero();
        assertThat(n.isDue(NOW)).isTrue();
        assertThat(n.getPublicId()).startsWith("ntf_");
    }

    @Test
    void waitsDoubleAfterEachFailedAttempt() {
        assertThat(SIX_TRIES.delayAfter(1)).isEqualTo(Duration.ofMinutes(1));
        assertThat(SIX_TRIES.delayAfter(2)).isEqualTo(Duration.ofMinutes(2));
        assertThat(SIX_TRIES.delayAfter(5)).isEqualTo(Duration.ofMinutes(16));
    }

    @Test
    void aPassingFailureStaysPendingUntilTheNextTry() {
        Notification n = queued();
        boolean gaveUp = n.recordFailure("Resend answered 503", false, SIX_TRIES, NOW);

        assertThat(gaveUp).isFalse();
        assertThat(n.getStatus()).isEqualTo(NotificationStatus.PENDING);
        assertThat(n.getAttemptCount()).isEqualTo(1);
        assertThat(n.getNextAttemptAt()).isEqualTo(NOW.plus(Duration.ofMinutes(1)));
        assertThat(n.isDue(NOW)).isFalse();
        assertThat(n.isDue(NOW.plus(Duration.ofMinutes(1)))).isTrue();
    }

    @Test
    void givesUpAfterTheLastAttempt() {
        Notification n = queued();
        Instant t = NOW;
        for (int i = 1; i < 6; i++) {
            assertThat(n.recordFailure("timeout", false, SIX_TRIES, t)).isFalse();
            t = n.getNextAttemptAt();
        }
        assertThat(n.recordFailure("timeout", false, SIX_TRIES, t)).isTrue();
        assertThat(n.getStatus()).isEqualTo(NotificationStatus.FAILED);
        assertThat(n.getAttemptCount()).isEqualTo(6);
        // 1 + 2 + 4 + 8 + 16 minutes between the six attempts
        assertThat(Duration.between(NOW, t)).isEqualTo(Duration.ofMinutes(31));
    }

    @Test
    void aPermanentFailureGivesUpAtOnce() {
        Notification n = queued();
        assertThat(n.recordFailure("Resend answered 422", true, SIX_TRIES, NOW)).isTrue();
        assertThat(n.getStatus()).isEqualTo(NotificationStatus.FAILED);
        assertThat(n.getLastError()).isEqualTo("Resend answered 422");
    }

    @Test
    void sentRecordsTheProviderIdAndClearsTheError() {
        Notification n = queued();
        n.recordFailure("timeout", false, SIX_TRIES, NOW);
        n.markSent("re_123", NOW.plusSeconds(60));
        assertThat(n.getStatus()).isEqualTo(NotificationStatus.SENT);
        assertThat(n.getAttemptCount()).isEqualTo(2);
        assertThat(n.getProviderId()).isEqualTo("re_123");
        assertThat(n.getLastError()).isNull();
        assertThatThrownBy(() -> n.markSent("re_456", NOW)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void staffCanOnlyRetryAFailedEmail() {
        Notification n = queued();
        assertThatThrownBy(() -> n.retryByStaff(NOW))
                .isInstanceOfSatisfying(DomainRuleViolation.class,
                        e -> assertThat(e.getCode()).isEqualTo("NOTIFICATION_NOT_RETRYABLE"));

        n.recordFailure("Resend answered 422", true, SIX_TRIES, NOW);
        n.retryByStaff(NOW.plusSeconds(600));
        assertThat(n.getStatus()).isEqualTo(NotificationStatus.PENDING);
        assertThat(n.getAttemptCount()).isZero();
        assertThat(n.isDue(NOW.plusSeconds(600))).isTrue();

        n.markSent("re_1", NOW.plusSeconds(601));
        assertThatThrownBy(() -> n.retryByStaff(NOW.plusSeconds(700))).isInstanceOf(DomainRuleViolation.class);
    }

    @Test
    void theWaitCanBeCountedFromTheStartOfTheRun() {
        Notification n = queued();
        Instant runStart = NOW;
        Instant failedAt = NOW.plusMillis(55);
        n.recordFailure("timeout", false, SIX_TRIES, failedAt, runStart);
        assertThat(n.getLastAttemptAt()).isEqualTo(failedAt);
        assertThat(n.getNextAttemptAt()).isEqualTo(NOW.plus(Duration.ofMinutes(1)));
    }
}
