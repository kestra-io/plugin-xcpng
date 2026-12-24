package io.kestra.plugin.xcpng;

import tech.vates.xenorchestra.client.ApiException;

import java.time.Duration;
import java.util.function.BooleanSupplier;

// what counts as an outage of XO and how to wait one out, shared by the task waiter and by XoReads
public final class XoOutage {
    static final Duration MAX_PAUSE = Duration.ofSeconds(30);
    // how often a pause between two retries looks for a kill
    private static final Duration KILL_CHECK = Duration.ofMillis(250);

    private final Duration firstPause;
    private Duration pause;
    private long startedAt;

    XoOutage(Duration firstPause) {
        this.firstPause = firstPause;
        this.pause = firstPause;
    }

    // what a retry can fix: a gateway error or no connection at all, but not a certificate failure
    public static boolean isOutage(ApiException e) {
        var code = e.getCode();
        return code == 0 ? !XoErrors.isCertificateFailure(e) : code >= 502 && code <= 504;
    }

    void start(long now) {
        startedAt = now;
        pause = firstPause;
    }

    /** What is left of {@code tolerance} for the outage in progress. */
    Duration tolerated(Duration tolerance, long now) {
        return tolerance.minusNanos(now - startedAt);
    }

    // in slices, so that a long pause does not hold back a kill; an interruption ends it at once
    void pause(Duration atMost, BooleanSupplier cancelled) throws InterruptedException {
        var duration = shortest(pause, atMost);
        var end = System.nanoTime() + duration.toNanos();
        for (var left = duration; left.isPositive() && !cancelled.getAsBoolean(); left = Duration.ofNanos(end - System.nanoTime())) {
            Thread.sleep(shortest(left, KILL_CHECK));
        }
        pause = shortest(pause.multipliedBy(2), MAX_PAUSE);
    }

    static Duration shortest(Duration first, Duration second) {
        return first.compareTo(second) <= 0 ? first : second;
    }
}
