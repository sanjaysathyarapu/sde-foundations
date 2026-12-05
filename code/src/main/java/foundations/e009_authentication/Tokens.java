package foundations.e009_authentication;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** Entry 009: a minimal HS256 JWT, enough to see what a signature proves and what it doesn't. */
public final class Tokens {

    /** sub = user id, sv = session version (for revocation), exp = expiry in epoch seconds. */
    public record Claims(String sub, int sv, long exp) {}

    // The header is fixed. verify() compares it byte for byte, so a token can't pick its own
    // algorithm (no "alg":"none", no switching to a key type the server didn't intend).
    private static final String HEADER = b64("{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(UTF_8));
    private static final Pattern PAYLOAD = Pattern.compile("\\{\"sub\":\"([A-Za-z0-9-]+)\",\"sv\":(\\d+),\"exp\":(\\d+)}");

    private final byte[] key;

    public Tokens(byte[] key) {
        // RFC 7518 §3.2: an HS256 key must be at least as long as the hash output (256 bits).
        if (key.length < 32) throw new IllegalArgumentException("HS256 key must be at least 32 bytes");
        this.key = key.clone();
    }

    public String issue(Claims c) {
        // Restricting sub keeps this hand-built JSON unambiguous; a real service uses a JSON library.
        if (!c.sub().matches("[A-Za-z0-9-]+")) throw new IllegalArgumentException("sub: letters, digits, '-'");
        String json = "{\"sub\":\"" + c.sub() + "\",\"sv\":" + c.sv() + ",\"exp\":" + c.exp() + "}";
        String signingInput = HEADER + "." + b64(json.getBytes(UTF_8));
        return signingInput + "." + b64(hmac(signingInput));
    }

    /** Checks header, signature and expiry, in that order. Says nothing about whether the session was revoked. */
    public Claims verify(String token, long nowEpochSeconds) {
        String[] parts = token.split("\\.", -1);
        if (parts.length != 3 || !parts[0].equals(HEADER)) throw new IllegalArgumentException("unexpected header");
        byte[] expected = hmac(parts[0] + "." + parts[1]);
        // isEqual takes the same time wherever the first differing byte is, so timing can't leak the MAC.
        if (!MessageDigest.isEqual(expected, Base64.getUrlDecoder().decode(parts[2]))) {
            throw new IllegalArgumentException("bad signature");
        }
        // Only now is the payload trusted: these bytes were produced by someone holding the key.
        Matcher m = PAYLOAD.matcher(new String(Base64.getUrlDecoder().decode(parts[1]), UTF_8));
        if (!m.matches()) throw new IllegalArgumentException("unexpected payload");
        Claims c = new Claims(m.group(1), Integer.parseInt(m.group(2)), Long.parseLong(m.group(3)));
        if (nowEpochSeconds >= c.exp()) throw new IllegalArgumentException("expired");
        return c;
    }

    private byte[] hmac(String signingInput) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(signingInput.getBytes(UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e); // every Java SE runtime ships HmacSHA256
        }
    }

    private static String b64(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
