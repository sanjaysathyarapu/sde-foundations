package foundations.e018_idempotency_keys;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Supplier;

/** Runs an unsafe operation at most once per (scope, key) and replays its response on retries. */
public final class IdempotencyStore {

    public record Response(int status, String body) {}

    /** Thrown by an operation that rejected its input before it changed anything. */
    public static final class NoEffect extends RuntimeException {
        private final Response response;

        public NoEffect(Response response) {
            super(response.body(), null, false, false);
            this.response = response;
        }
    }

    // response == null marks a claim whose first request is still executing.
    private record Entry(String fingerprint, Response response) {}

    private final ConcurrentMap<String, Entry> entries = new ConcurrentHashMap<>();

    public Response handle(String scope, String key, String fingerprint, Supplier<Response> operation) {
        // The scope (account, tenant) is part of the identity, so two clients that pick the
        // same key can neither block each other nor read each other's stored response.
        String id = scope + '\u0000' + key;
        Entry claim = new Entry(fingerprint, null);
        Entry existing = entries.putIfAbsent(id, claim); // atomic: exactly one caller wins the claim
        if (existing != null) {
            if (!existing.fingerprint().equals(fingerprint)) {
                return new Response(422, "idempotency key reused with a different request");
            }
            if (existing.response() == null) {
                return new Response(409, "a request with this idempotency key is in progress");
            }
            return existing.response(); // replay the first outcome; the operation doesn't run again
        }

        Response result;
        try {
            result = operation.get();
        } catch (NoEffect e) {
            entries.remove(id, claim); // nothing happened, so release the key for a corrected retry
            return e.response;
        } catch (RuntimeException e) {
            // The outcome is unknown: the operation may have taken effect before it failed.
            // Recording the failure stops a retry from running it a second time.
            result = new Response(500, "internal error");
        }
        entries.put(id, new Entry(fingerprint, result));
        return result;
    }
}
