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

    /** Why an attempt failed, which decides what happens to the email. */
    enum FailureKind {
        /** May work later (timeout, provider down, rate limited): retry this email after a wait. */
        RETRY,
        /** This email can never be sent as it is (bad address, changed payload): FAILED at once. */
        PERMANENT,
        /**
         * The provider refuses <em>every</em> email until someone fixes our setup or the quota
         * resets (bad API key, unverified sender, quota used up). Not this email's fault: it keeps
         * its attempts and stays PENDING, and the worker pauses.
         */
        PROVIDER_REFUSED
    }

    /** The attempt failed, for the given kind of reason. */
    record Failed(String error, FailureKind kind) implements Result {
    }

    /** False when no provider is set up (no API key): the worker then leaves emails PENDING. */
    boolean isConfigured();

    /** Never throws for a provider problem: it reports it as {@link Failed}. */
    Result send(OutgoingEmail email);
}
