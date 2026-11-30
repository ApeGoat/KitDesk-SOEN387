package com.kitdesk.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.kitdesk.support.ApiTestBase;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/**
 * The logs are structured (one JSON object per line) and every line written for a request
 * carries that request's correlation id, the same one the client gets back in the header and in
 * any error body.
 */
@ExtendWith(OutputCaptureExtension.class)
class StructuredLogTest extends ApiTestBase {

    @Test
    void everyRequestLogsOneJsonLineWithItsCorrelationId(CapturedOutput output) throws Exception {
        String id = UUID.randomUUID().toString();
        Resp r = send("GET", "/categories", token("alice@kitdesk.test"), null, "X-Correlation-Id", id);
        assertThat(r.raw().headers().firstValue("X-Correlation-Id")).hasValue(id);

        JsonNode line = requestLine(output, id);
        assertThat(line.path("@timestamp").asText()).isNotBlank();
        assertThat(line.path("log").path("level").asText()).isEqualTo("INFO");
        assertThat(line.path("service").path("name").asText()).isEqualTo("kitdesk");
        assertThat(line.path("http").path("method").asText()).isEqualTo("GET");
        assertThat(line.path("url").path("path").asText()).isEqualTo("/categories");
        assertThat(line.path("http").path("status").asInt()).isEqualTo(200);
        assertThat(line.path("message").asText()).isEqualTo("GET /categories -> 200 in "
                + line.path("durationMs").asLong() + " ms");
    }

    @Test
    void aRefusedRequestIsLoggedUnderTheIdInItsErrorBody(CapturedOutput output) throws Exception {
        Resp r = get("/reservations", null);   // no token
        assertThat(r.status()).isEqualTo(401);
        String id = r.text("correlationId");

        JsonNode line = requestLine(output, id);
        assertThat(line.path("http").path("status").asInt()).isEqualTo(401);
    }

    @Test
    void everyLineDuringARequestCarriesItsId(CapturedOutput output) throws Exception {
        // A staff cancel writes a line of its own (ReservationService) besides the request line.
        Resp booked = book("alice@kitdesk.test", "CAM-R5-01", 1, 2);
        String id = UUID.randomUUID().toString();
        send("POST", "/reservations/" + booked.text("id") + "/cancel", token("staff@kitdesk.test"), null,
                "Idempotency-Key", newKey(), "If-Match-Version", "0", "X-Correlation-Id", id);

        List<JsonNode> lines = linesWith(output, id);
        assertThat(lines).extracting(l -> l.path("message").asText())
                .anyMatch(m -> m.startsWith("Staff user") && m.contains(booked.text("id")))
                .anyMatch(m -> m.startsWith("POST /reservations/"));
    }

    // ---------------------------------------------------------------------------------------

    private JsonNode requestLine(CapturedOutput output, String id) throws InterruptedException {
        List<JsonNode> lines = linesWith(output, id).stream()
                .filter(l -> l.path("log").path("logger").asText().endsWith("CorrelationIdFilter"))
                .toList();
        assertThat(lines).hasSize(1);
        return lines.get(0);
    }

    /** The JSON log lines whose correlationId is {@code id}. Waits briefly: the request line is written last. */
    private static List<JsonNode> linesWith(CapturedOutput output, String id) throws InterruptedException {
        for (int tries = 0; tries < 20; tries++) {
            List<JsonNode> found = new ArrayList<>();
            for (String raw : output.getOut().split("\\R")) {
                if (!raw.startsWith("{") || !raw.contains(id)) {
                    continue;
                }
                try {
                    JsonNode json = JSON.readTree(raw);
                    if (id.equals(json.path("correlationId").asText())) {
                        found.add(json);
                    }
                } catch (Exception notJson) {
                    // a line from something else that happens to start with "{"
                }
            }
            if (found.stream().anyMatch(l -> l.path("log").path("logger").asText().endsWith("CorrelationIdFilter"))) {
                return found;
            }
            Thread.sleep(50);
        }
        return List.of();
    }

    @Test
    void healthChecksDontAddRequestLines(CapturedOutput output) throws Exception {
        String id = UUID.randomUUID().toString();
        send("GET", "/health/live", null, null, "X-Correlation-Id", id);
        send("GET", "/categories", token("alice@kitdesk.test"), null, "X-Correlation-Id", id);
        // Waits for the /categories line, then checks no line was written for the probe.
        assertThat(linesWith(output, id)).extracting(l -> l.path("url").path("path").asText())
                .contains("/categories").doesNotContain("/health/live");
    }
}
