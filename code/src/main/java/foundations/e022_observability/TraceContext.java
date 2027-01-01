package foundations.e022_observability;

import java.util.HexFormat;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The identity of one span, propagated between services in the W3C traceparent header. */
public record TraceContext(String traceId, String spanId, String parentSpanId, boolean sampled) {

    // Version 00 only: 2-32-16-2 lowercase hex digits. Newer versions are treated as invalid to keep this short.
    private static final Pattern TRACEPARENT =
            Pattern.compile("00-([0-9a-f]{32})-([0-9a-f]{16})-([0-9a-f]{2})");

    /** Server side: continue the caller's trace, or start a new one when the header is missing or malformed. */
    public static TraceContext serverSpan(String traceparent, boolean sampleNewTraces) {
        if (traceparent != null) {
            Matcher m = TRACEPARENT.matcher(traceparent.trim());
            // All-zero IDs are invalid by the spec; a broken header must not stop the request, only the trace.
            if (m.matches() && !isZero(m.group(1)) && !isZero(m.group(2))) {
                boolean sampled = (Integer.parseInt(m.group(3), 16) & 0x01) != 0; // bit 0 = sampled
                return new TraceContext(m.group(1), randomHex(8), m.group(2), sampled);
            }
        }
        // Head sampling: the root decides once, and every downstream span inherits the decision.
        return new TraceContext(randomHex(16), randomHex(8), null, sampleNewTraces);
    }

    /** A child span in the same trace, e.g. around an outgoing call or a database query. */
    public TraceContext child() { return new TraceContext(traceId, randomHex(8), spanId, sampled); }

    /** The header for an outgoing request: the receiver's parent is this span. */
    public String traceparent() { return "00-" + traceId + "-" + spanId + "-" + (sampled ? "01" : "00"); }

    /** Fields every log line carries, so a log search can jump to the trace and back. */
    public String logFields() { return "trace_id=" + traceId + " span_id=" + spanId; }

    private static boolean isZero(String hex) { return hex.chars().allMatch(c -> c == '0'); }

    private static String randomHex(int bytes) {
        byte[] b = new byte[bytes];
        do ThreadLocalRandom.current().nextBytes(b); while (isZero(HexFormat.of().formatHex(b)));
        return HexFormat.of().formatHex(b);
    }
}
