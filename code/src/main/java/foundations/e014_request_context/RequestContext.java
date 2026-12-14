package foundations.e014_request_context;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

/** Per-request context held in a thread-local, for a server that runs each request on one thread. */
public final class RequestContext {
    private RequestContext() {}

    public record Context(String requestId, String userId) {}

    // One slot per thread. Correct only while the request stays on the thread that bound it.
    private static final ThreadLocal<Context> CURRENT = new ThreadLocal<>();

    public static Optional<Context> current() { return Optional.ofNullable(CURRENT.get()); }

    /** Binds ctx for the duration of work, then restores what was there before, even if work throws. */
    public static <T> T runWith(Context ctx, Supplier<T> work) {
        Context previous = CURRENT.get();
        CURRENT.set(ctx);
        try {
            return work.get();
        } finally {
            // Pooled threads outlive requests: a value left here would be the next request's "context".
            if (previous == null) CURRENT.remove(); else CURRENT.set(previous);
        }
    }

    /** Captures the context on the submitting thread so a task run on a pool thread sees the same one. */
    public static Runnable propagate(Runnable task) {
        Context captured = CURRENT.get(); // read now, on the caller's thread, not when the task runs
        if (captured == null) return task;
        return () -> runWith(captured, () -> { task.run(); return null; });
    }

    /** Reuses the caller's ID when it is safe to log, otherwise mints one. */
    public static String correlationId(String inbound) {
        // The header is untrusted: limit length and alphabet so it can't forge log lines or bloat them.
        return inbound != null && inbound.matches("[A-Za-z0-9._-]{1,64}") ? inbound : UUID.randomUUID().toString();
    }

    /** Headers for an outgoing call, so the next service logs under the same ID. */
    public static Map<String, String> outboundHeaders() {
        return current().map(c -> Map.of("x-request-id", c.requestId())).orElse(Map.of());
    }

    /** A stand-in for a logging MDC: every line written during the request carries its ID. */
    public static String logLine(String message) {
        return "request_id=" + current().map(Context::requestId).orElse("-") + " " + message;
    }
}
