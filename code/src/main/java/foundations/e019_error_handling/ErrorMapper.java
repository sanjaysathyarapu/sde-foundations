package foundations.e019_error_handling;

import java.util.Map;

/** Translates exceptions into RFC 9457 problem details at the edge of the service. */
public final class ErrorMapper {

    /** Expected failures the domain declares. Each one maps to exactly one client-visible type. */
    public sealed interface DomainError permits NotFound, Conflict, Invalid {}
    public record NotFound(String resource, String id) implements DomainError {}
    public record Conflict(String reason) implements DomainError {}
    public record Invalid(Map<String, String> fieldErrors) implements DomainError {}

    /** Carries a DomainError through layers that only know how to throw. */
    public static final class DomainException extends RuntimeException {
        final DomainError error;

        public DomainException(DomainError error) {
            super(error.toString(), null, false, false); // expected outcome: no stack trace needed
            this.error = error;
        }
    }

    /** The response body. `type` is the stable contract; `title` and `detail` are for humans. */
    public record Problem(String type, String title, int status, String detail, Map<String, Object> extensions) {}

    private static final String BASE = "https://example.com/problems/";

    private ErrorMapper() {}

    public static Problem toProblem(Throwable thrown, String requestId) {
        if (thrown instanceof DomainException e) {
            // A switch over a sealed interface is exhaustive: adding a new DomainError
            // without a mapping is a compile error, not a silent 500 in production.
            return switch (e.error) {
                case NotFound n -> new Problem(BASE + "not-found", "Resource not found", 404,
                        n.resource() + " " + n.id() + " does not exist", Map.of());
                case Conflict c -> new Problem(BASE + "conflict", "Request conflicts with current state", 409,
                        c.reason(), Map.of());
                case Invalid i -> new Problem(BASE + "validation", "Request is invalid", 422,
                        "One or more fields are invalid", Map.of("errors", i.fieldErrors()));
            };
        }
        // Anything else is a bug or an outage. The full exception is logged once, here, with the
        // request ID; the client gets the ID and nothing from the exception (no message, no class,
        // no stack trace), because those can expose SQL, file paths or library versions.
        System.getLogger("errors").log(System.Logger.Level.ERROR, "request " + requestId + " failed", thrown);
        return new Problem("about:blank", "Internal Server Error", 500,
                "An unexpected error occurred", Map.of("requestId", requestId));
    }
}
