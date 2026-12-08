package foundations.e010_password_storage;

import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

/**
 * Salted, slow password hashing with PBKDF2-HMAC-SHA256, using only the JDK.
 * Stored format: {@code pbkdf2_sha256$<iterations>$<base64 salt>$<base64 hash>}.
 * For learning; production code should prefer Argon2id or bcrypt from a maintained library.
 */
public final class PasswordHasher {
    private static final String PREFIX = "pbkdf2_sha256";
    private static final int SALT_BYTES = 16;   // 128 bits: unique per user, no lookup table can cover it
    private static final int HASH_BITS = 256;   // the SHA-256 output size; longer output only costs the defender
    private static final SecureRandom RANDOM = new SecureRandom();

    private final int iterations;

    /** OWASP's Password Storage Cheat Sheet recommends 600,000 iterations for PBKDF2-HMAC-SHA256. */
    public PasswordHasher(int iterations) {
        if (iterations < 1) throw new IllegalArgumentException("iterations must be positive");
        this.iterations = iterations;
    }

    public String hash(char[] password) {
        byte[] salt = new byte[SALT_BYTES];
        RANDOM.nextBytes(salt); // a fresh salt per call: equal passwords get unequal hashes
        return format(iterations, salt, derive(password, salt, iterations));
    }

    public boolean verify(char[] password, String stored) {
        String[] parts = stored.split("\\$", -1);
        if (parts.length != 4 || !parts[0].equals(PREFIX)) throw new IllegalArgumentException("unknown hash format");
        // Re-derive with the parameters saved alongside the hash, not the current ones:
        // a hash made at a lower cost years ago must still verify.
        int storedIterations = Integer.parseInt(parts[1]);
        byte[] salt = Base64.getDecoder().decode(parts[2]);
        byte[] expected = Base64.getDecoder().decode(parts[3]);
        // Constant-time comparison: the time taken doesn't reveal how many leading bytes match.
        return MessageDigest.isEqual(expected, derive(password, salt, storedIterations));
    }

    /** True when the stored hash is cheaper than today's setting; rehash after a successful login. */
    public boolean needsRehash(String stored) {
        return Integer.parseInt(stored.split("\\$", -1)[1]) < iterations;
    }

    private static byte[] derive(char[] password, byte[] salt, int iterations) {
        PBEKeySpec spec = new PBEKeySpec(password, salt, iterations, HASH_BITS);
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("PBKDF2WithHmacSHA256 ships with the JDK's SunJCE provider", e);
        } finally {
            spec.clearPassword(); // the spec holds its own copy of the password; wipe it
        }
    }

    private static String format(int iterations, byte[] salt, byte[] hash) {
        Base64.Encoder b64 = Base64.getEncoder().withoutPadding();
        return PREFIX + "$" + iterations + "$" + b64.encodeToString(salt) + "$" + b64.encodeToString(hash);
    }
}
