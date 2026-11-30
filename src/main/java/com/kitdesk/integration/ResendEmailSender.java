package com.kitdesk.integration;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kitdesk.service.EmailSender;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Sends email through Resend's HTTP API ({@code POST /emails}).
 *
 * <ul>
 *   <li><b>Timeout</b>: connecting and the whole request each give up after
 *       {@code kitdesk.resend.timeout} (5 s), so a slow Resend can't hold the worker.</li>
 *   <li><b>Idempotency</b>: every request carries {@code Idempotency-Key} = the email's id. Resend
 *       keeps keys for 24 hours and answers a repeat with the first email instead of sending a
 *       second one; all of our retries finish well inside that window.</li>
 *   <li><b>What a failure means</b> (Resend's error names, from its error docs):
 *     <ul>
 *       <li>Retry this email later: a timeout, no connection, 5xx, 429 rate limiting, and 409
 *           {@code concurrent_idempotent_requests} (Resend is still handling the same key).</li>
 *       <li>The provider refuses every email (our setup or account, not this email): 401 and 403
 *           (bad or revoked key, unverified sender, test sender used for someone else) and the
 *           daily or monthly quota. The worker pauses and the email waits, attempts unchanged.</li>
 *       <li>Permanent for this email: any other 4xx (bad address, bad field), and 409
 *           {@code invalid_idempotent_request} (the same key came back with a different email,
 *           which Resend will refuse for 24 hours).</li>
 *     </ul></li>
 * </ul>
 * The API key comes from the environment ({@code RESEND_API_KEY}) and is never logged.
 */
@Component
public class ResendEmailSender implements EmailSender {

    private static final int MAX_ERROR_LENGTH = 300;

    private final String apiKey;
    private final String from;
    private final URI emailsUri;
    private final String redirectTo;
    private final Duration timeout;
    private final HttpClient http;
    private final ObjectMapper json;

    public ResendEmailSender(@Value("${kitdesk.resend.api-key:}") String apiKey,
                             @Value("${kitdesk.resend.from:Kit Desk <onboarding@resend.dev>}") String from,
                             @Value("${kitdesk.resend.base-url:https://api.resend.com}") String baseUrl,
                             @Value("${kitdesk.resend.redirect-to:}") String redirectTo,
                             @Value("${kitdesk.resend.timeout:PT5S}") Duration timeout,
                             ObjectMapper json) {
        this.apiKey = apiKey == null ? "" : apiKey.trim();
        this.from = from;
        this.emailsUri = URI.create(baseUrl.replaceAll("/+$", "") + "/emails");
        this.redirectTo = redirectTo == null ? "" : redirectTo.trim();
        this.timeout = timeout;
        this.json = json;
        this.http = HttpClient.newBuilder().connectTimeout(timeout).build();
    }

    @Override
    public boolean isConfigured() {
        return !apiKey.isEmpty();
    }

    @Override
    public Result send(OutgoingEmail email) {
        HttpRequest request;
        try {
            request = HttpRequest.newBuilder(emailsUri)
                    .timeout(timeout)
                    .header("Authorization", "Bearer " + apiKey)
                    .header("Content-Type", "application/json")
                    .header("Idempotency-Key", email.idempotencyKey())
                    .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(payload(email))))
                    .build();
        } catch (JsonProcessingException e) {
            return new Failed("Could not build the request: " + e.getOriginalMessage(), FailureKind.PERMANENT);
        }
        HttpResponse<String> response;
        try {
            response = http.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (HttpTimeoutException e) {
            return new Failed("Resend did not answer within " + timeout.toSeconds() + " s", FailureKind.RETRY);
        } catch (IOException e) {
            return new Failed("Could not reach Resend: " + e.getClass().getSimpleName()
                    + (e.getMessage() == null ? "" : " " + e.getMessage()), FailureKind.RETRY);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Failed("Interrupted while sending", FailureKind.RETRY);
        }
        return interpret(response.statusCode(), response.body());
    }

    /**
     * Resend's body for one email. With {@code kitdesk.resend.redirect-to} set (demo only: Resend's
     * test sender may only send to the account owner), every email goes to that address instead,
     * and says who it was meant for. The payload still depends only on the email, so a retry sends
     * exactly the same request.
     */
    private Map<String, Object> payload(OutgoingEmail email) {
        String to = email.to();
        String text = email.text();
        if (!redirectTo.isEmpty()) {
            text = "[Demo: this email was meant for " + email.to() + "]\n\n" + text;
            to = redirectTo;
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("from", from);
        body.put("to", List.of(to));
        body.put("subject", email.subject());
        body.put("text", text);
        return body;
    }

    private Result interpret(int status, String body) {
        if (status >= 200 && status < 300) {
            String id = readField(body, "id");
            return new Accepted(id == null ? "unknown" : id);
        }
        String name = readField(body, "name");
        String message = readField(body, "message");
        String error = "Resend answered " + status + (name == null ? "" : " " + name)
                + (message == null ? "" : ": " + message);
        if (error.length() > MAX_ERROR_LENGTH) {
            error = error.substring(0, MAX_ERROR_LENGTH);
        }
        return new Failed(error, kindOf(status, name));
    }

    static FailureKind kindOf(int status, String name) {
        if (status >= 500) {
            return FailureKind.RETRY;
        }
        if (status == 401 || status == 403) {
            return FailureKind.PROVIDER_REFUSED;
        }
        if (status == 429) {
            boolean quota = "daily_quota_exceeded".equals(name) || "monthly_quota_exceeded".equals(name);
            return quota ? FailureKind.PROVIDER_REFUSED : FailureKind.RETRY;
        }
        if (status == 409) {
            return "invalid_idempotent_request".equals(name) ? FailureKind.PERMANENT : FailureKind.RETRY;
        }
        return FailureKind.PERMANENT;
    }

    private String readField(String body, String field) {
        if (body == null || body.isBlank()) {
            return null;
        }
        try {
            JsonNode node = json.readTree(body).path(field);
            return node.isMissingNode() || node.isNull() ? null : node.asText();
        } catch (JsonProcessingException e) {
            return null;
        }
    }
}
