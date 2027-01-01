package foundations.e022_observability;

import java.util.Arrays;

/** A fixed-bucket latency histogram, the shape Prometheus and OpenTelemetry export. */
public final class LatencyHistogram {
    private final double[] bounds; // ascending upper bounds in seconds; one extra bucket catches the rest (+Inf)
    private final long[] counts;
    private long total;
    private double sum;

    public LatencyHistogram(double... bounds) {
        this.bounds = bounds.clone();
        this.counts = new long[bounds.length + 1];
    }

    // Memory is fixed by the bucket count, not by traffic: a million requests cost the same as ten.
    public synchronized void observe(double seconds) {
        int i = 0;
        while (i < bounds.length && seconds > bounds[i]) i++;
        counts[i]++;
        total++;
        sum += seconds;
    }

    public synchronized double mean() { return total == 0 ? Double.NaN : sum / total; }

    /** Instances are aggregated by adding buckets. Percentiles can't be added or averaged; buckets can. */
    public synchronized void merge(LatencyHistogram other) {
        if (!Arrays.equals(bounds, other.bounds)) throw new IllegalArgumentException("bucket bounds differ");
        for (int i = 0; i < counts.length; i++) counts[i] += other.counts[i];
        total += other.total;
        sum += other.sum;
    }

    /** Estimates a quantile (0 < q <= 1) assuming values are spread evenly inside their bucket. */
    public synchronized double quantile(double q) {
        if (total == 0) return Double.NaN;
        double rank = q * total;
        long seen = 0;
        for (int i = 0; i < counts.length; i++) {
            if (counts[i] > 0 && seen + counts[i] >= rank) {
                // Past the last bound there is no upper edge: report the highest bound we know.
                if (i == bounds.length) return bounds[bounds.length - 1];
                double lower = i == 0 ? 0 : bounds[i - 1];
                return lower + (bounds[i] - lower) * (rank - seen) / counts[i];
            }
            seen += counts[i];
        }
        return bounds[bounds.length - 1];
    }
}
