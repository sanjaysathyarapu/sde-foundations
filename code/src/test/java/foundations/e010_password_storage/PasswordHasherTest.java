package foundations.e010_password_storage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class PasswordHasherTest {

    // Low cost keeps the suite fast. Production uses the OWASP figure (600,000).
    private final PasswordHasher hasher = new PasswordHasher(1_000);

    @Test
    void correctPasswordVerifies() {
        String stored = hasher.hash("correct horse battery staple".toCharArray());
        assertTrue(hasher.verify("correct horse battery staple".toCharArray(), stored));
    }

    @Test
    void wrongPasswordFails() {
        String stored = hasher.hash("correct horse battery staple".toCharArray());
        assertFalse(hasher.verify("correct horse battery stapler".toCharArray(), stored));
    }

    @Test
    void samePasswordGetsDifferentHashesBecauseOfTheSalt() {
        String a = hasher.hash("hunter2hunter2".toCharArray());
        String b = hasher.hash("hunter2hunter2".toCharArray());
        // Two users with the same password can't be spotted in a dump, and a
        // precomputed table would need one entry per possible salt.
        assertNotEquals(a, b);
        assertTrue(hasher.verify("hunter2hunter2".toCharArray(), a));
        assertTrue(hasher.verify("hunter2hunter2".toCharArray(), b));
    }

    @Test
    void storedStringCarriesItsOwnParameters() {
        String[] parts = hasher.hash("pw-for-format-test".toCharArray()).split("\\$");
        assertEquals(4, parts.length);
        assertEquals("pbkdf2_sha256", parts[0]);
        assertEquals("1000", parts[1]);
    }

    @Test
    void oldCheaperHashStillVerifiesAndIsFlaggedForRehash() {
        String legacy = new PasswordHasher(500).hash("long-lived password".toCharArray());
        PasswordHasher current = new PasswordHasher(2_000);
        // verify() uses the 500 stored in the string, not its own 2,000.
        assertTrue(current.verify("long-lived password".toCharArray(), legacy));
        assertTrue(current.needsRehash(legacy));
        assertFalse(current.needsRehash(current.hash("long-lived password".toCharArray())));
    }

    @Test
    void hashingWipesThePasswordCopyButNotTheCallersArray() {
        char[] password = "do-not-wipe-mine".toCharArray();
        hasher.hash(password);
        // PBEKeySpec copies the array, so clearing the spec leaves the caller's array alone.
        // Wiping the caller's array is the caller's decision.
        assertArrayEquals("do-not-wipe-mine".toCharArray(), password);
    }

    @Test
    void unknownFormatIsRejectedLoudly() {
        assertThrows(IllegalArgumentException.class,
                () -> hasher.verify("pw".toCharArray(), "$2a$10$abcdefghijklmnopqrstuv"));
    }
}
