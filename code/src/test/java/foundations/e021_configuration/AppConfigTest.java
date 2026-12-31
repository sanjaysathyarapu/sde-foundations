package foundations.e021_configuration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import foundations.e021_configuration.AppConfig.ConfigException;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class AppConfigTest {

    private static final String DB = "postgresql://app:hunter2@db.internal:5432/app";

    private static Map<String, String> validEnv() {
        Map<String, String> env = new HashMap<>();
        env.put("DATABASE_URL", DB);
        env.put("API_KEY", "sk-live-abc123");
        return env;
    }

    @Test
    void optionalKeysFallBackToSafeDefaults() {
        AppConfig c = AppConfig.load(validEnv());
        assertEquals(8080, c.port());
        assertEquals(Duration.ofSeconds(5), c.httpTimeout());
        assertFalse(c.phoneEnabled()); // no credential, integration off
        assertEquals(DB, c.databaseUrl().value());
    }

    @Test
    void everyProblemIsReportedInOneFailure() {
        Map<String, String> env = Map.of("PORT", "80a", "HTTP_TIMEOUT", "5s", "API_KEY", "   ");
        ConfigException e = assertThrows(ConfigException.class, () -> AppConfig.load(env));
        assertEquals(List.of(
                "DATABASE_URL is required",
                "PORT has an invalid value",
                "HTTP_TIMEOUT has an invalid value", // ISO-8601 "PT5S", not "5s"
                "API_KEY is required"),              // blank counts as missing
                e.problems);
    }

    @Test
    void aPortOutOfRangeIsRejected() {
        Map<String, String> env = validEnv();
        env.put("PORT", "70000");
        ConfigException e = assertThrows(ConfigException.class, () -> AppConfig.load(env));
        assertEquals(List.of("PORT must be between 1 and 65535"), e.problems);
    }

    @Test
    void thePresenceOfACredentialSwitchesAnIntegrationOn() {
        Map<String, String> env = validEnv();
        env.put("TWILIO_AUTH_TOKEN", "tok-123");
        assertTrue(AppConfig.load(env).phoneEnabled());
    }

    @Test
    void secretsNeverAppearInToStringOrErrors() {
        String printed = AppConfig.load(validEnv()).toString();
        assertFalse(printed.contains("hunter2"));
        assertFalse(printed.contains("sk-live-abc123"));

        // A secret pasted into the wrong variable must not be echoed by the error either.
        Map<String, String> env = validEnv();
        env.put("DATABASE_URL", "sk-live-abc123");
        ConfigException e = assertThrows(ConfigException.class, () -> AppConfig.load(env));
        assertFalse(e.getMessage().contains("sk-live-abc123"));
    }
}
