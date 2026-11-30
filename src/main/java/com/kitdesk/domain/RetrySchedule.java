package com.kitdesk.domain;

import java.time.Duration;
import java.util.Objects;

/**
 * How often an email is tried and how long to wait in between: the first retry after
 * {@code firstDelay}, then twice as long each time (1, 2, 4, 8, 16 minutes with the defaults).
 * {@code maxAttempts} counts every attempt, the first one included.
 */
public record RetrySchedule(int maxAttempts, Duration firstDelay) {

    public RetrySchedule {
        Objects.requireNonNull(firstDelay, "firstDelay");
        if (maxAttempts < 1) {
            throw new IllegalArgumentException("maxAttempts must be at least 1");
        }
        if (firstDelay.isNegative()) {
            throw new IllegalArgumentException("firstDelay must not be negative");
        }
    }

    /** The wait after the given failed attempt (1 = the first attempt): firstDelay × 2^(attempt−1). */
    public Duration delayAfter(int failedAttempt) {
        int doublings = Math.max(0, Math.min(failedAttempt - 1, 20));
        return firstDelay.multipliedBy(1L << doublings);
    }
}
