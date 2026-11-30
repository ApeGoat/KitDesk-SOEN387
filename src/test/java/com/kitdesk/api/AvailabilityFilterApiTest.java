package com.kitdesk.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.kitdesk.support.ApiTestBase;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The 1.2.0 availability filter on GET /models/{modelId}/units: only units that could be booked
 * for the whole range. Without the filter, the 1.1.0 answer is unchanged (the backward-compatible
 * part).
 */
class AvailabilityFilterApiTest extends ApiTestBase {

    static final String BOB = "bob@kitdesk.test";

    String token;
    String r5;

    @BeforeEach
    void findTheR5() {
        token = token("alice@kitdesk.test");
        r5 = get("/models?category=CAMERA", token).body().path("models").get(0).path("id").asText();
    }

    @Test
    void withoutTheFilterEveryUnitIsListedAsBefore() {
        insertReservation(BOB, "CAM-R5-01", TODAY.plusDays(2), TODAY.plusDays(4), "RESERVED");
        jdbc.update("UPDATE units SET active = FALSE WHERE asset_tag = 'CAM-R5-02'");

        assertThat(tags(get("/models/" + r5 + "/units", token)))
                .containsExactly("CAM-R5-01", "CAM-R5-02", "CAM-R5-03");
    }

    @Test
    void onlyUnitsFreeOnEveryDayOfTheRangeAreListed() {
        insertReservation(BOB, "CAM-R5-01", TODAY.plusDays(2), TODAY.plusDays(4), "RESERVED");

        assertThat(tags(units(TODAY.plusDays(4), TODAY.plusDays(6)))).containsExactly("CAM-R5-02", "CAM-R5-03");
        assertThat(tags(units(TODAY.plusDays(5), TODAY.plusDays(6))))
                .containsExactly("CAM-R5-01", "CAM-R5-02", "CAM-R5-03");
    }

    @Test
    void outOfServiceAndOverdueUnitsAreLeftOut() {
        jdbc.update("UPDATE units SET active = FALSE WHERE asset_tag = 'CAM-R5-02'");
        // Picked up, due back yesterday, not returned: busy from today on
        insertReservation(BOB, "CAM-R5-03", TODAY.minusDays(3), TODAY.minusDays(1), "PICKED_UP");

        assertThat(tags(units(TODAY, TODAY.plusDays(1)))).containsExactly("CAM-R5-01");
    }

    @Test
    void whatTheFilterShowsCanBeBooked() {
        insertReservation(BOB, "CAM-R5-01", TODAY.plusDays(2), TODAY.plusDays(4), "RESERVED");
        LocalDate from = TODAY.plusDays(3);
        LocalDate to = TODAY.plusDays(5);

        Resp listed = units(from, to);
        String firstFree = listed.body().path("units").get(0).path("assetTag").asText();
        assertThat(book("alice@kitdesk.test", firstFree, 3, 5).status()).isEqualTo(201);
        assertThat(book("student01@kitdesk.test", "CAM-R5-01", 3, 5).status()).isEqualTo(409);
    }

    @Test
    void badRangesAre400() {
        String base = "/models/" + r5 + "/units";
        assertThat(get(base + "?availableFrom=" + TODAY, token).code()).isEqualTo("INVALID_REQUEST");
        assertThat(get(base + "?availableTo=" + TODAY, token).code()).isEqualTo("INVALID_REQUEST");

        Resp backwards = units(TODAY.plusDays(3), TODAY.plusDays(1));
        assertThat(backwards.status()).isEqualTo(400);
        assertThat(backwards.text("message")).contains("availableTo").doesNotContain("endDate");

        assertThat(units(TODAY, TODAY.plusDays(10)).status()).isEqualTo(400);   // 11 days
        assertThat(units(TODAY.minusDays(1), TODAY.plusDays(1)).status()).isEqualTo(400);   // started yesterday
        assertThat(get(base + "?availableFrom=tomorrow&availableTo=" + TODAY, token).status()).isEqualTo(400);
    }

    @Test
    void anUnknownModelIsStill404() {
        Resp r = get("/models/mdl_0000000000000000/units?availableFrom=" + TODAY + "&availableTo=" + TODAY, token);
        assertThat(r.status()).isEqualTo(404);
    }

    // ---------------------------------------------------------------------------------------

    private Resp units(LocalDate from, LocalDate to) {
        return get("/models/" + r5 + "/units?availableFrom=" + from + "&availableTo=" + to, token);
    }

    private static List<String> tags(Resp r) {
        assertThat(r.status()).isEqualTo(200);
        List<String> out = new ArrayList<>();
        for (JsonNode u : r.body().path("units")) {
            out.add(u.path("assetTag").asText());
        }
        return out;
    }
}
