package com.kitdesk.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.kitdesk.support.ApiTestBase;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.Test;

/**
 * The test front end is plain static files at /app/. The page loads without a token (it has
 * no data of its own); every API call it makes still needs one.
 */
class FrontEndTest extends ApiTestBase {

    @Test
    void thePageLoadsWithoutAToken() {
        HttpResponse<String> page = send("GET", "/app/", null, null).raw();
        assertThat(page.statusCode()).isEqualTo(200);
        assertThat(page.headers().firstValue("Content-Type").orElse("")).startsWith("text/html");
        assertThat(page.body()).contains("<title>Kit Desk test client</title>");

        assertThat(send("GET", "/app/app.js", null, null).raw().statusCode()).isEqualTo(200);
        assertThat(send("GET", "/app/app.css", null, null).raw().statusCode()).isEqualTo(200);
    }

    @Test
    void theBareAddressRedirectsToThePage() {
        HttpResponse<String> r = send("GET", "/app", null, null).raw();
        assertThat(r.statusCode()).isEqualTo(302);
        assertThat(r.headers().firstValue("Location").orElse("")).endsWith("/app/");
    }

    @Test
    void theApiStillNeedsATokenAndNothingElseOpensUp() {
        assertThat(get("/reservations", null).status()).isEqualTo(401);
        assertThat(get("/application", null).status()).isEqualTo(401);   // only /app and /app/... are public
    }

    @Test
    void theScriptNeverWritesApiTextAsHtml() {
        // Values from the API go in with textContent, so they can't inject markup or script.
        String js = send("GET", "/app/app.js", null, null).raw().body();
        assertThat(js).doesNotContain("innerHTML").doesNotContain("outerHTML").doesNotContain("insertAdjacentHTML");
    }
}
