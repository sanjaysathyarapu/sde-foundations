package foundations.e022_observability;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class ObservabilityTest {

    private static final String INBOUND = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";
    private static final double[] BOUNDS = {0.1, 0.25, 0.5, 1.0};

    @Test
    void aServerSpanContinuesTheCallersTrace() {
        TraceContext span = TraceContext.serverSpan(INBOUND, false);
        assertEquals("4bf92f3577b34da6a3ce929d0e0e4736", span.traceId());
        assertEquals("00f067aa0ba902b7", span.parentSpanId()); // the caller's span is our parent
        assertTrue(span.sampled()); // the caller's decision wins over our own default

        TraceContext db = span.child();
        assertEquals(span.traceId(), db.traceId());
        assertEquals(span.spanId(), db.parentSpanId());
        assertEquals("00-" + span.traceId() + "-" + db.spanId() + "-01", db.traceparent());
    }

    @Test
    void aMalformedHeaderStartsANewTraceInsteadOfFailing() {
        for (String bad : new String[] {null, "garbage", INBOUND.toUpperCase(),
                "00-00000000000000000000000000000000-00f067aa0ba902b7-01"}) {
            TraceContext span = TraceContext.serverSpan(bad, false);
            assertNull(span.parentSpanId());
            assertEquals(32, span.traceId().length());
            assertNotEquals("00000000000000000000000000000000", span.traceId());
            assertFalse(span.sampled());
        }
    }

    @Test
    void theMeanHidesTheTailThatAPercentileShows() {
        LatencyHistogram h = new LatencyHistogram(BOUNDS);
        for (int i = 0; i < 90; i++) h.observe(0.05);
        for (int i = 0; i < 10; i++) h.observe(0.9);
        assertEquals(0.135, h.mean(), 1e-9);       // "135 ms on average" looks healthy
        assertEquals(0.95, h.quantile(0.99), 1e-9); // 1 in 10 requests takes ~0.9 s; the estimate says 0.95
    }

    @Test
    void mergingBucketsGivesTheFleetPercentileAveragingPercentilesDoesNot() {
        LatencyHistogram a = new LatencyHistogram(BOUNDS), b = new LatencyHistogram(BOUNDS);
        for (int i = 0; i < 100; i++) { a.observe(0.05); b.observe(0.9); }
        double averaged = (a.quantile(0.99) + b.quantile(0.99)) / 2; // ≈ 0.55 s: no request took that long
        a.merge(b);
        assertEquals(0.547, averaged, 1e-9);
        assertEquals(0.99, a.quantile(0.99), 1e-9); // true fleet p99 is 0.9 s, inside the 0.5–1.0 bucket
    }

    @Test
    void valuesBeyondTheLastBucketReportTheHighestKnownBound() {
        LatencyHistogram h = new LatencyHistogram(BOUNDS);
        h.observe(30.0);
        assertEquals(1.0, h.quantile(0.5), 1e-9); // "at least 1 s" is all a bucketed histogram can say
    }
}
