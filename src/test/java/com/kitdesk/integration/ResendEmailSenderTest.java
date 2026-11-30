package com.kitdesk.integration;

import static org.assertj.core.api.Assertions.assertThat;

import com.kitdesk.service.EmailSender.FailureKind;
import org.junit.jupiter.api.Test;

/** How each Resend answer is classified (error names from Resend's error docs). */
class ResendEmailSenderTest {

    @Test
    void serverErrorsAndRateLimitsAreRetried() {
        assertThat(ResendEmailSender.kindOf(500, "internal_server_error")).isEqualTo(FailureKind.RETRY);
        assertThat(ResendEmailSender.kindOf(503, null)).isEqualTo(FailureKind.RETRY);
        assertThat(ResendEmailSender.kindOf(429, "rate_limit_exceeded")).isEqualTo(FailureKind.RETRY);
        assertThat(ResendEmailSender.kindOf(409, "concurrent_idempotent_requests")).isEqualTo(FailureKind.RETRY);
    }

    @Test
    void ourSetupOrQuotaIsTheProvidersRefusal() {
        assertThat(ResendEmailSender.kindOf(401, "missing_api_key")).isEqualTo(FailureKind.PROVIDER_REFUSED);
        assertThat(ResendEmailSender.kindOf(403, "invalid_api_key")).isEqualTo(FailureKind.PROVIDER_REFUSED);
        assertThat(ResendEmailSender.kindOf(403, "validation_error")).isEqualTo(FailureKind.PROVIDER_REFUSED);
        assertThat(ResendEmailSender.kindOf(429, "daily_quota_exceeded")).isEqualTo(FailureKind.PROVIDER_REFUSED);
        assertThat(ResendEmailSender.kindOf(429, "monthly_quota_exceeded")).isEqualTo(FailureKind.PROVIDER_REFUSED);
    }

    @Test
    void aBadEmailOrAChangedPayloadIsPermanent() {
        assertThat(ResendEmailSender.kindOf(422, "validation_error")).isEqualTo(FailureKind.PERMANENT);
        assertThat(ResendEmailSender.kindOf(400, "invalid_idempotency_key")).isEqualTo(FailureKind.PERMANENT);
        assertThat(ResendEmailSender.kindOf(409, "invalid_idempotent_request")).isEqualTo(FailureKind.PERMANENT);
    }
}
