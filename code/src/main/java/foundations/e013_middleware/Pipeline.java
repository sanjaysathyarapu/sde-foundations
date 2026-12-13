package foundations.e013_middleware;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** A request pipeline from plain functions: a middleware takes a request and the rest of the chain. */
public final class Pipeline {
    private Pipeline() {}

    public record Request(String path, Map<String, String> headers) {
        // Context is added by passing a new request inward, so outer layers never see inner edits.
        public Request with(String name, String value) { return new Request(path, put(headers, name, value)); }
    }

    public record Response(int status, Map<String, String> headers, String body) {
        public Response with(String name, String value) { return new Response(status, put(headers, name, value), body); }
    }

    @FunctionalInterface public interface Handler { Response handle(Request req); }
    @FunctionalInterface public interface Middleware { Response handle(Request req, Handler next); }

    /** Wraps from the inside out, so chain.get(0) is outermost: it sees the request first and the response last. */
    public static Handler compose(List<Middleware> chain, Handler endpoint) {
        Handler h = endpoint;
        for (int i = chain.size() - 1; i >= 0; i--) {
            Middleware m = chain.get(i);
            Handler next = h; // captured per iteration; capturing h itself would make every layer call itself
            h = req -> m.handle(req, next);
        }
        return h;
    }

    /** Turns an exception from any inner layer into a response, instead of a dropped connection. */
    public static Middleware errors() {
        return (req, next) -> {
            try { return next.handle(req); }
            catch (RuntimeException e) { return new Response(500, Map.of(), "internal error"); } // never echo e's message
        };
    }

    /** Reuses a well-formed caller ID or mints one, and echoes it so both sides can find the same request in logs. */
    public static Middleware requestId() {
        return (req, next) -> {
            String id = req.headers().get("x-request-id");
            if (id == null || !id.matches("[A-Za-z0-9-]{1,64}")) id = UUID.randomUUID().toString(); // untrusted input
            return next.handle(req.with("x-request-id", id)).with("x-request-id", id);
        };
    }

    /** Short-circuits: without credentials, no inner layer and no endpoint runs. */
    public static Middleware requireAuth() {
        return (req, next) -> req.headers().containsKey("authorization")
                ? next.handle(req)
                : new Response(401, Map.of(), "unauthorized");
    }

    private static Map<String, String> put(Map<String, String> m, String k, String v) {
        Map<String, String> copy = new HashMap<>(m);
        copy.put(k, v);
        return Map.copyOf(copy);
    }
}
