package com.kitdesk.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.kitdesk.service.OutboxWorker;
import com.kitdesk.support.ApiTestBase;
import com.kitdesk.support.Concurrently;
import com.kitdesk.support.FakeResend;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The email outbox end to end: bookings and cancels queue emails in their own transaction, the
 * worker sends them to a fake Resend, and failures are retried, given up on, and retried by staff.
 * The worker is called directly (its schedule is off in tests). Retries are due at once here
 * (no wait between attempts), with 3 attempts and a 1-second timeout.
 */
class OutboxApiTest extends ApiTestBase {

    static final String ALICE = "alice@kitdesk.test";
    static final String BOB = "bob@kitdesk.test";
    static final String STAFF = "staff@kitdesk.test";
    static final String API_KEY = "re_test_key";

    static final FakeResend RESEND = new FakeResend();

    @DynamicPropertySource
    static void useFakeResend(DynamicPropertyRegistry registry) {
        registry.add("kitdesk.resend.api-key", () -> API_KEY);
        registry.add("kitdesk.resend.base-url", RESEND::baseUrl);
        registry.add("kitdesk.resend.timeout", () -> "PT1S");
        registry.add("kitdesk.outbox.max-attempts", () -> "3");
        registry.add("kitdesk.outbox.first-retry-delay", () -> "PT0S");
    }

    @AfterAll
    static void stopFake() {
        RESEND.close();
    }

    @Autowired
    OutboxWorker worker;

    @BeforeEach
    void resetFake() {
        RESEND.reset();
    }

    // --- queueing ------------------------------------------------------------------------

    @Test
    void bookingQueuesAConfirmationThatTheWorkerSendsWithItsIdAsTheIdempotencyKey() throws Exception {
        Resp booked = book(ALICE, "CAM-R5-01", 1, 3);
        assertThat(booked.status()).isEqualTo(201);

        Map<String, Object> row = onlyNotification();
        assertThat(row.get("type")).isEqualTo("CONFIRMATION");
        assertThat(row.get("status")).isEqualTo("PENDING");
        assertThat(row.get("recipient")).isEqualTo(ALICE);
        // Logged under the booking request's correlation id
        assertThat(row.get("correlation_id"))
                .isEqualTo(booked.raw().headers().firstValue("X-Correlation-Id").orElseThrow());
        assertThat(RESEND.received()).isEmpty();   // nothing is sent during the request

        OutboxWorker.Run run = worker.sendDue();

        assertThat(run.sent()).isEqualTo(1);
        assertThat(RESEND.received()).hasSize(1);
        FakeResend.Received sent = RESEND.received().get(0);
        assertThat(sent.idempotencyKey()).isEqualTo(row.get("public_id"));
        assertThat(sent.authorization()).isEqualTo("Bearer " + API_KEY);
        JsonNode body = JSON.readTree(sent.body());
        assertThat(body.path("to").get(0).asText()).isEqualTo(ALICE);
        assertThat(body.path("subject").asText()).contains("CAM-R5-01");
        assertThat(body.path("text").asText()).contains(booked.text("id"));

        Map<String, Object> after = onlyNotification();
        assertThat(after.get("status")).isEqualTo("SENT");
        assertThat(after.get("attempt_count")).isEqualTo(1);
        assertThat((String) after.get("provider_id")).startsWith("re_");
    }

    @Test
    void cancelQueuesACancellationWhoeverCancels() {
        Resp a = book(ALICE, "CAM-R5-01", 1, 2);
        Resp b = book(BOB, "CAM-R5-02", 1, 2);
        assertThat(change(ALICE, a.text("id"), "cancel", a.body().path("version").asLong()).status()).isEqualTo(200);
        assertThat(change(STAFF, b.text("id"), "cancel", b.body().path("version").asLong()).status()).isEqualTo(200);

        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT type, recipient, body FROM notifications WHERE type = 'CANCELLATION' ORDER BY id");
        assertThat(rows).hasSize(2);
        assertThat(rows.get(0).get("recipient")).isEqualTo(ALICE);
        assertThat((String) rows.get(0).get("body")).contains("You cancelled");
        assertThat(rows.get(1).get("recipient")).isEqualTo(BOB);
        assertThat((String) rows.get(1).get("body")).contains("equipment desk cancelled");
    }

    @Test
    void aRefusedBookingQueuesNothing() {
        assertThat(book(ALICE, "CAM-R5-01", 1, 3).status()).isEqualTo(201);
        assertThat(book(BOB, "CAM-R5-01", 2, 4).status()).isEqualTo(409);   // same unit, same days
        assertThat(count("SELECT count(*) FROM notifications")).isEqualTo(1);
    }

    @Test
    void aReplayedBookingQueuesItsEmailOnce() {
        String key = newKey();
        assertThat(book(ALICE, "CAM-R5-01", 1, 3, key).status()).isEqualTo(201);
        assertThat(book(ALICE, "CAM-R5-01", 1, 3, key).status()).isEqualTo(201);   // replay
        assertThat(count("SELECT count(*) FROM notifications")).isEqualTo(1);
    }

    // --- failures ------------------------------------------------------------------------

    @Test
    void bookingWorksWhileResendIsDownAndTheEmailGoesOutOnALaterTry() throws Exception {
        RESEND.answer(503, "Service unavailable");

        assertThat(book(ALICE, "CAM-R5-01", 1, 3).status()).isEqualTo(201);
        OutboxWorker.Run first = worker.sendDue();
        assertThat(first.retryLater()).isEqualTo(1);
        Map<String, Object> waiting = onlyNotification();
        assertThat(waiting.get("status")).isEqualTo("PENDING");
        assertThat(waiting.get("attempt_count")).isEqualTo(1);
        assertThat((String) waiting.get("last_error")).contains("503");

        OutboxWorker.Run second = worker.sendDue();
        assertThat(second.sent()).isEqualTo(1);
        assertThat(onlyNotification().get("status")).isEqualTo("SENT");

        // Both attempts were the same request under the same key, so Resend could never send it twice.
        List<FakeResend.Received> got = RESEND.received();
        assertThat(got).hasSize(2);
        assertThat(got.get(1).idempotencyKey()).isEqualTo(got.get(0).idempotencyKey());
        assertThat(got.get(1).body()).isEqualTo(got.get(0).body());
    }

    @Test
    void aTimeoutIsRetried() {
        RESEND.hang(2500);   // longer than the 1-second timeout

        book(ALICE, "CAM-R5-01", 1, 3);
        assertThat(worker.sendDue().retryLater()).isEqualTo(1);
        Map<String, Object> row = onlyNotification();
        assertThat(row.get("status")).isEqualTo("PENDING");
        assertThat((String) row.get("last_error")).contains("did not answer");
    }

    @Test
    void aRefusedEmailFailsAtOnceAndStaffCanPutItBack() {
        RESEND.answer(422, "Invalid `to` field");
        Resp booked = book(ALICE, "CAM-R5-01", 1, 3);

        assertThat(worker.sendDue().failed()).isEqualTo(1);
        assertThat(RESEND.received()).hasSize(1);   // not retried: it can't succeed
        assertThat(booked.status()).isEqualTo(201);
        // The booking itself stands
        assertThat(get("/reservations/" + booked.text("id"), token(ALICE)).text("status")).isEqualTo("RESERVED");

        Resp failedList = get("/notifications", token(STAFF));   // FAILED is the default filter
        assertThat(failedList.status()).isEqualTo(200);
        JsonNode failed = failedList.body().path("notifications");
        assertThat(failed).hasSize(1);
        assertThat(failed.get(0).path("reservationId").asText()).isEqualTo(booked.text("id"));
        assertThat(failed.get(0).path("attemptCount").asInt()).isEqualTo(1);
        assertThat(failed.get(0).path("lastError").asText()).contains("422");
        String id = failed.get(0).path("id").asText();

        Resp retried = send("POST", "/notifications/" + id + "/retry", token(STAFF), null);
        assertThat(retried.status()).isEqualTo(202);
        assertThat(retried.text("status")).isEqualTo("PENDING");

        Resp again = send("POST", "/notifications/" + id + "/retry", token(STAFF), null);
        assertThat(again.status()).isEqualTo(409);
        assertThat(again.code()).isEqualTo("NOTIFICATION_NOT_RETRYABLE");

        assertThat(worker.sendDue().sent()).isEqualTo(1);
        assertThat(get("/notifications?status=SENT", token(STAFF)).body().path("notifications")).hasSize(1);
        assertThat(get("/notifications", token(STAFF)).body().path("notifications")).isEmpty();
    }

    @Test
    void afterTheLastAttemptTheEmailIsFailedForStaff() {
        RESEND.answer(500, "boom").answer(500, "boom").answer(500, "boom");
        book(ALICE, "CAM-R5-01", 1, 3);

        assertThat(worker.sendDue().retryLater()).isEqualTo(1);
        assertThat(worker.sendDue().retryLater()).isEqualTo(1);
        assertThat(worker.sendDue().failed()).isEqualTo(1);

        Map<String, Object> row = onlyNotification();
        assertThat(row.get("status")).isEqualTo("FAILED");
        assertThat(row.get("attempt_count")).isEqualTo(3);
        assertThat(worker.sendDue().total()).isZero();   // never picked again on its own
    }

    @Test
    void aBadApiKeyIsPermanent() {
        RESEND.answer(401, "API key is invalid");
        book(ALICE, "CAM-R5-01", 1, 3);
        assertThat(worker.sendDue().failed()).isEqualTo(1);
    }

    @Test
    void twoWorkersAtOnceSendEachEmailOnce() throws Exception {
        for (int i = 1; i <= 10; i++) {
            String student = "student%02d@kitdesk.test".formatted(i);
            assertThat(book(student, "CAM-R5-01", i, i).status()).isEqualTo(201);
        }
        RESEND.slowDownBy(100);   // so the workers' runs overlap

        List<Callable<OutboxWorker.Run>> workers = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            workers.add(worker::sendDue);
        }
        var outcomes = Concurrently.run(workers);

        assertThat(outcomes).allMatch(Concurrently.Outcome::succeeded);
        assertThat(outcomes.stream().mapToInt(o -> o.value().sent()).sum()).isEqualTo(10);
        assertThat(RESEND.received()).hasSize(10);
        assertThat(RESEND.countByKey()).hasSize(10).allSatisfy((key, n) -> assertThat(n).isEqualTo(1L));
        assertThat(count("SELECT count(*) FROM notifications WHERE status = 'SENT'")).isEqualTo(10);
    }

    // --- access ----------------------------------------------------------------------------

    @Test
    void onlyStaffCanListOrRetry() {
        Resp list = get("/notifications", token(ALICE));
        assertThat(list.status()).isEqualTo(403);
        assertThat(list.code()).isEqualTo("FORBIDDEN");

        Resp retry = send("POST", "/notifications/ntf_0000000000000000/retry", token(ALICE), null);
        assertThat(retry.status()).isEqualTo(403);

        assertThat(get("/notifications", null).status()).isEqualTo(401);
    }

    @Test
    void unknownIdIs404AndUnknownStatusIs400() {
        Resp missing = send("POST", "/notifications/ntf_0000000000000000/retry", token(STAFF), null);
        assertThat(missing.status()).isEqualTo(404);
        assertThat(missing.code()).isEqualTo("NOT_FOUND");

        Resp badStatus = get("/notifications?status=LOST", token(STAFF));
        assertThat(badStatus.status()).isEqualTo(400);
        assertThat(badStatus.code()).isEqualTo("INVALID_REQUEST");
    }

    // ---------------------------------------------------------------------------------------

    private Map<String, Object> onlyNotification() {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM notifications");
        assertThat(rows).hasSize(1);
        return rows.get(0);
    }

    private int count(String sql) {
        return jdbc.queryForObject(sql, Integer.class);
    }
}
