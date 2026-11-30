package com.kitdesk.service;

/**
 * The outbox worker's view of the email provider. The real one (Resend) lives in the
 * {@code integration} package; the service layer only depends on this interface, so tests can
 * swap in a fake and the provider could change without touching the use cases.
 */
public interface EmailSender {

    /** One email. {@code idempotencyKey} is the same on every attempt of the same email. */
    record OutgoingEmail(String idempotencyKey, String to, String subject, String text) {
    }

    /** What came of one attempt. */
    sealed interface Result permits Accepted, Failed {
    }

    /** The provider took the email. {@code providerId} is its id for it. */
    record Accepted(String providerId) implements Result {
    }

    /**
     * The attempt failed. {@code permanent} means trying again can't help (the provider refused the
     * request itself, e.g. a bad address or API key); otherwise it may work later (timeout,
     * provider down, rate limited).
     */
    record Failed(String error, boolean permanent) implements Result {
    }

    /** False when no provider is set up (no API key): the worker then leaves emails PENDING. */
    boolean isConfigured();

    /** Never throws for a provider problem: it reports it as {@link Failed}. */
    Result send(OutgoingEmail email);
}
