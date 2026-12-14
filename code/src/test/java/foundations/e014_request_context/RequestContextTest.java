package foundations.e014_request_context;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import foundations.e014_request_context.RequestContext.Context;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

class RequestContextTest {

    private static final Context REQ_A = new Context("req-a", "user-1");
    private static final Context REQ_B = new Context("req-b", "user-2");

    /** Code deep in the call stack, with no context parameter, as a repository or client would be. */
    private static String deepInTheCallStack() {
        return RequestContext.logLine("loaded order 42");
    }

    @Test
    void codeDeepInTheCallStackSeesTheRequestWithoutParameters() {
        String line = RequestContext.runWith(REQ_A, RequestContextTest::deepInTheCallStack);
        assertEquals("request_id=req-a loaded order 42", line);
        assertEquals(Map.of("x-request-id", "req-a"), RequestContext.runWith(REQ_A, RequestContext::outboundHeaders));
    }

    @Test
    void contextIsClearedAfterTheRequestEvenWhenItThrows() {
        assertThrows(IllegalStateException.class, () -> RequestContext.runWith(REQ_A, () -> {
            throw new IllegalStateException("handler failed");
        }));
        // The same thread now serves another request: it must not inherit req-a or user-1.
        assertEquals(Optional.empty(), RequestContext.current());
        assertEquals("request_id=- idle", RequestContext.logLine("idle"));
    }

    @Test
    void nestedScopeRestoresTheOuterContext() {
        String outerAfterInner = RequestContext.runWith(REQ_A, () -> {
            RequestContext.runWith(REQ_B, () -> null);
            return RequestContext.current().orElseThrow().requestId();
        });
        assertEquals("req-a", outerAfterInner);
    }

    @Test
    void poolThreadDoesNotSeeTheContextUnlessItIsPropagated() throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            String[] seen = new String[2];
            RequestContext.runWith(REQ_A, () -> {
                try {
                    // Plain submit: the task runs on another thread, whose slot is empty.
                    pool.submit(() -> { seen[0] = RequestContext.logLine("async"); }).get();
                    Future<?> f = pool.submit(RequestContext.propagate(() -> { seen[1] = RequestContext.logLine("async"); }));
                    f.get();
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
                return null;
            });
            assertEquals("request_id=- async", seen[0]);
            assertEquals("request_id=req-a async", seen[1]);
            // propagate() cleaned up after itself, so the pooled thread is empty again.
            assertEquals(Optional.empty(), pool.submit(RequestContext::current).get());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void wellFormedCallerIdIsReusedAndUnsafeOnesAreReplaced() {
        assertEquals("abc-123", RequestContext.correlationId("abc-123"));
        String forged = RequestContext.correlationId("abc\nrequest_id=admin");
        assertNotEquals("abc\nrequest_id=admin", forged);
        assertTrue(forged.matches("[0-9a-f-]{36}"), "expected a fresh UUID, got " + forged);
        assertNotEquals(RequestContext.correlationId(null), RequestContext.correlationId(null));
        assertEquals(36, RequestContext.correlationId("x".repeat(65)).length()); // too long: replaced
    }
}
