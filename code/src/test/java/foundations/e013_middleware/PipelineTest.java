package foundations.e013_middleware;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import foundations.e013_middleware.Pipeline.Handler;
import foundations.e013_middleware.Pipeline.Middleware;
import foundations.e013_middleware.Pipeline.Request;
import foundations.e013_middleware.Pipeline.Response;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class PipelineTest {

    private static final Handler OK = req -> new Response(200, Map.of(), "hello");
    private static final Handler BOOM = req -> { throw new IllegalStateException("db password is hunter2"); };

    /** Records when it is entered and when it returns, to make the onion visible. */
    private static Middleware trace(String name, List<String> log) {
        return (req, next) -> {
            log.add(name + " in");
            Response res = next.handle(req);
            log.add(name + " out");
            return res;
        };
    }

    @Test
    void firstRegisteredRunsFirstOnTheWayInAndLastOnTheWayOut() {
        List<String> log = new ArrayList<>();
        Handler h = Pipeline.compose(List.of(trace("A", log), trace("B", log)), req -> {
            log.add("endpoint");
            return OK.handle(req);
        });
        h.handle(new Request("/", Map.of()));
        assertEquals(List.of("A in", "B in", "endpoint", "B out", "A out"), log);
    }

    @Test
    void shortCircuitStopsInnerLayersAndTheEndpoint() {
        List<String> log = new ArrayList<>();
        Handler h = Pipeline.compose(List.of(trace("outer", log), Pipeline.requireAuth(), trace("inner", log)), OK);
        Response res = h.handle(new Request("/orders", Map.of()));
        assertEquals(401, res.status());
        assertEquals(List.of("outer in", "outer out"), log); // outer still sees the 401 on the way out
    }

    @Test
    void errorLayerMapsExceptionsWithoutLeakingTheMessage() {
        Response res = Pipeline.compose(List.of(Pipeline.errors()), BOOM).handle(new Request("/", Map.of()));
        assertEquals(500, res.status());
        assertFalse(res.body().contains("hunter2"));
    }

    @Test
    void orderDecidesWhetherA500CarriesTheRequestId() {
        Request req = new Request("/", Map.of("x-request-id", "abc-123"));
        // requestId outside errors: the error becomes a response first, then the ID is added to it.
        Response good = Pipeline.compose(List.of(Pipeline.requestId(), Pipeline.errors()), BOOM).handle(req);
        assertEquals("abc-123", good.headers().get("x-request-id"));
        // errors outside requestId: the exception unwinds through requestId, which never gets to add the header.
        Response bad = Pipeline.compose(List.of(Pipeline.errors(), Pipeline.requestId()), BOOM).handle(req);
        assertEquals(500, bad.status());
        assertNull(bad.headers().get("x-request-id"));
    }

    @Test
    void malformedCallerIdIsReplaced() {
        Handler h = Pipeline.compose(List.of(Pipeline.requestId()), OK);
        Response res = h.handle(new Request("/", Map.of("x-request-id", "x\nFAKE LOG LINE")));
        assertNotEquals("x\nFAKE LOG LINE", res.headers().get("x-request-id"));
        assertEquals(36, res.headers().get("x-request-id").length()); // a fresh UUID
    }
}
