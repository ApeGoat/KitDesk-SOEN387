package com.kitdesk.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.kitdesk.domain.Role;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import org.junit.jupiter.api.Test;

/** What counts as a forged token, including the trap the front end's demo button used to fall into. */
class JwtTokensTest {

    final JwtTokens tokens = new JwtTokens("unit-test-secret-0123456789-abcdefghijkl", Duration.ofMinutes(30),
            Clock.systemUTC());

    @Test
    void aTokenWithItsRoleSwappedIsRefused() {
        String[] parts = tokens.issue(7L, Role.STUDENT).split("\\.");
        String payload = new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8);
        String forgedPayload = payload.replace("\"STUDENT\"", "\"STAFF\"");
        assertThat(forgedPayload).isNotEqualTo(payload);

        String forged = parts[0] + "." + Base64.getUrlEncoder().withoutPadding()
                .encodeToString(forgedPayload.getBytes(StandardCharsets.UTF_8)) + "." + parts[2];
        assertThat(tokens.verify(forged)).isEmpty();
    }

    @Test
    void changingTheFirstSignatureCharacterIsRefused() {
        String[] parts = tokens.issue(7L, Role.STUDENT).split("\\.");
        char first = parts[2].charAt(0);
        String forged = parts[0] + "." + parts[1] + "." + (first == 'A' ? 'B' : 'A') + parts[2].substring(1);
        assertThat(tokens.verify(forged)).isEmpty();
    }

    /**
     * Why the demo button doesn't touch the signature's last character: 32 bytes of HMAC are 43
     * base64url characters, and the last one carries 2 unused bits. 'A' and 'B' differ only in
     * those bits, so swapping them gives back the very same signature, and the token is valid.
     */
    @Test
    void theLastSignatureCharacterHasUnusedBits() {
        for (long id = 1; id < 2000; id++) {
            String token = tokens.issue(id, Role.STUDENT);
            if (token.endsWith("A")) {
                String sameSignature = token.substring(0, token.length() - 1) + "B";
                assertThat(tokens.verify(sameSignature)).isPresent();
                return;
            }
        }
        throw new AssertionError("no token ending in A in 2000 tries");
    }
}
