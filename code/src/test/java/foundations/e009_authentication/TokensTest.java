package foundations.e009_authentication;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import foundations.e009_authentication.Tokens.Claims;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class TokensTest {

    private static final byte[] KEY = "0123456789abcdef0123456789abcdef".getBytes(UTF_8);
    private static final long NOW = 1_800_000_000L;
    private final Tokens tokens = new Tokens(KEY);

    private static String b64(String s) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(s.getBytes(UTF_8));
    }

    @Test
    void issuedTokenVerifies() {
        Claims claims = new Claims("user-42", 0, NOW + 900);
        assertEquals(claims, tokens.verify(tokens.issue(claims), NOW));
    }

    @Test
    void payloadIsReadableWithoutTheKey() {
        // Signed is not encrypted: anyone holding the token can base64url-decode the claims.
        String payload = tokens.issue(new Claims("user-42", 0, NOW + 900)).split("\\.")[1];
        String json = new String(Base64.getUrlDecoder().decode(payload), UTF_8);
        assertTrue(json.contains("\"sub\":\"user-42\""));
    }

    @Test
    void editingThePayloadBreaksTheSignature() {
        String[] parts = tokens.issue(new Claims("user-42", 0, NOW + 900)).split("\\.");
        String forged = parts[0] + "." + b64("{\"sub\":\"admin\",\"sv\":0,\"exp\":" + (NOW + 900) + "}") + "." + parts[2];
        assertThrows(IllegalArgumentException.class, () -> tokens.verify(forged, NOW));
    }

    @Test
    void algNoneIsRejected() {
        // The classic attack: claim "no signature needed" and send an empty signature segment.
        String unsigned = b64("{\"alg\":\"none\",\"typ\":\"JWT\"}") + "."
                + b64("{\"sub\":\"admin\",\"sv\":0,\"exp\":" + (NOW + 900) + "}") + ".";
        assertThrows(IllegalArgumentException.class, () -> tokens.verify(unsigned, NOW));
    }

    @Test
    void tokenFromAnotherKeyIsRejected() {
        Tokens other = new Tokens("ffffffffffffffffffffffffffffffff".getBytes(UTF_8));
        String token = other.issue(new Claims("user-42", 0, NOW + 900));
        assertThrows(IllegalArgumentException.class, () -> tokens.verify(token, NOW));
    }

    @Test
    void expiryIsExclusive() {
        String token = tokens.issue(new Claims("user-42", 0, NOW + 900));
        assertEquals("user-42", tokens.verify(token, NOW + 899).sub());
        assertThrows(IllegalArgumentException.class, () -> tokens.verify(token, NOW + 900));
    }

    @Test
    void validSignatureDoesNotMeanTheSessionIsLive() {
        // Stand-in for a users table with a session_version column.
        Map<String, Integer> sessionVersion = new HashMap<>(Map.of("user-42", 0));
        String token = tokens.issue(new Claims("user-42", sessionVersion.get("user-42"), NOW + 900));

        sessionVersion.put("user-42", 1); // "sign out everywhere" or a password change

        Claims claims = tokens.verify(token, NOW); // still verifies: nothing in the token changed
        int current = sessionVersion.get(claims.sub());
        assertNotEquals(current, claims.sv(), "only a server-side lookup sees the revocation");
    }

    @Test
    void shortKeysAreRefused() {
        assertThrows(IllegalArgumentException.class, () -> new Tokens("short".getBytes(UTF_8)));
    }
}
