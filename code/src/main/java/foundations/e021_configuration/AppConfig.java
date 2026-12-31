package foundations.e021_configuration;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/** Typed configuration, read and validated once at startup from environment-style key/value pairs. */
public record AppConfig(Secret databaseUrl, int port, Duration httpTimeout, Secret apiKey, boolean phoneEnabled) {

    /** A value that must never be printed. toString is the usual leak path: logs, exception messages, debuggers. */
    public record Secret(String value) {
        @Override public String toString() { return "Secret[****]"; }
    }

    /** Lists every problem at once, so a broken deploy is fixed in one pass, not one restart per key. */
    public static final class ConfigException extends RuntimeException {
        public final List<String> problems;
        ConfigException(List<String> problems) {
            super("Invalid configuration: " + String.join("; ", problems));
            this.problems = List.copyOf(problems);
        }
    }

    // Takes a Map, not System.getenv() directly, so tests can pass any environment without touching the process.
    public static AppConfig load(Map<String, String> env) {
        List<String> problems = new ArrayList<>();
        // No default: a database URL that silently defaults is how a laptop ends up talking to production.
        Secret db = read(env, "DATABASE_URL", null, AppConfig::postgresUrl, problems);
        Integer port = read(env, "PORT", "8080", Integer::valueOf, problems);
        Duration timeout = read(env, "HTTP_TIMEOUT", "PT5S", Duration::parse, problems);
        Secret key = read(env, "API_KEY", null, Secret::new, problems);
        if (port != null && (port < 1 || port > 65535)) problems.add("PORT must be between 1 and 65535");
        if (!problems.isEmpty()) throw new ConfigException(problems);
        // An optional integration is switched on by the presence of its credential; only the boolean is kept.
        String token = env.get("TWILIO_AUTH_TOKEN");
        return new AppConfig(db, port, timeout, key, token != null && !token.isBlank());
    }

    private static Secret postgresUrl(String raw) {
        String scheme = URI.create(raw).getScheme();
        if (!"postgres".equals(scheme) && !"postgresql".equals(scheme)) throw new IllegalArgumentException();
        return new Secret(raw); // the URL usually embeds a password, so it is a secret too
    }

    private static <T> T read(Map<String, String> env, String name, String fallback,
                              Function<String, T> parser, List<String> problems) {
        String raw = env.get(name);
        if (raw == null || raw.isBlank()) { // an empty variable is almost always a mistake, not a value
            if (fallback == null) { problems.add(name + " is required"); return null; }
            raw = fallback;
        }
        try {
            return parser.apply(raw.trim());
        } catch (RuntimeException e) {
            // Name the key, never echo the value or e.getMessage(): the value may be a secret in the wrong variable.
            problems.add(name + " has an invalid value");
            return null;
        }
    }
}
