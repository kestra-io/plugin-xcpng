package io.kestra.plugin.xcpng;

import org.slf4j.Logger;
import tech.vates.xenorchestra.client.ApiException;

import java.time.Duration;
import java.util.function.BooleanSupplier;

/**
 * Reads made once an action was started on XO: an outage, as {@link XoTaskWaiter} defines it, is retried with a growing
 * pause for up to the tolerance without a break, never past the deadline. Only for reads: a call that starts an action
 * must not be replayed. One instance per run, so that an outage is not tolerated anew by each read.
 */
public final class XoReads {
    public static final Duration DEFAULT_PAUSE = XoTaskWaiter.DEFAULT_PAUSE;
    public static final Duration DEFAULT_TOLERANCE = XoTaskWaiter.OUTAGE_TOLERANCE;
    private static final Duration MIN_TIMEOUT = Duration.ofSeconds(1);

    @FunctionalInterface
    public interface Read<T> {
        T call(Duration timeout) throws ApiException;
    }

    private final Logger logger;
    private final BooleanSupplier cancelled;
    private final long deadline;
    private final Duration tolerance;
    private final String advice;
    private final XoOutage outage;
    private boolean ongoing;
    private long ongoingSince;
    private long lost;

    /**
     * @param deadline  {@link System#nanoTime()} after which nothing is retried
     * @param advice    what may still be happening on XO, ending the error when the reads are given up
     */
    public XoReads(Logger logger, BooleanSupplier cancelled, long deadline, Duration firstPause, Duration tolerance, String advice) {
        this.logger = logger;
        this.cancelled = cancelled;
        this.deadline = deadline;
        this.tolerance = tolerance;
        this.advice = advice;
        this.outage = new XoOutage(firstPause);
    }

    /** Time spent in the outages that are over: from the first failed attempt to the first one XO answered. */
    public Duration lost() {
        return Duration.ofNanos(lost);
    }

    public <T> T read(String action, Read<T> read) throws InterruptedException {
        while (true) {
            var attempt = System.nanoTime();
            var timeout = XoOutage.shortest(Duration.ofNanos(deadline - attempt), XoConnection.READ_TIMEOUT);
            ApiException failure;
            try {
                var result = read.call(timeout.compareTo(MIN_TIMEOUT) < 0 ? MIN_TIMEOUT : timeout);
                answered(attempt);
                return result;
            } catch (ApiException e) {
                failure = e;
            }

            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedException();
            }
            failIfCancelled(action);
            var translated = XoErrors.translate(action, failure);
            if (!XoOutage.isOutage(failure)) {
                answered(attempt);
                throw translated;
            }

            var now = System.nanoTime();
            if (!ongoing) {
                ongoing = true;
                ongoingSince = attempt;
                outage.start(now);
                logger.warn("Cannot {}, retrying for up to {}: {}", action, XoOutage.shortest(tolerance, left()), translated.getMessage());
            } else {
                logger.debug("Still cannot {}: {}", action, translated.getMessage());
            }
            var tolerated = outage.tolerated(tolerance, now);
            if (!tolerated.isPositive()) {
                throw givenUp(translated, "Gave up after " + tolerance + " without an answer.");
            }
            outage.pause(XoOutage.shortest(tolerated, left()), cancelled);
            failIfCancelled(action);
            if (!left().isPositive()) {
                throw givenUp(translated, "The wait timeout ran out while Xen Orchestra could not be read.");
            }
        }
    }

    private Duration left() {
        var left = Duration.ofNanos(deadline - System.nanoTime());
        return left.isNegative() ? Duration.ZERO : left;
    }

    private void answered(long attempt) {
        if (ongoing) {
            ongoing = false;
            lost += attempt - ongoingSince;
            logger.info("Xen Orchestra answers again");
        }
    }

    private IllegalStateException givenUp(IllegalStateException failure, String why) {
        return new IllegalStateException(failure.getMessage() + " " + why + " " + advice);
    }

    private void failIfCancelled(String action) {
        if (cancelled.getAsBoolean()) {
            throw new IllegalStateException("Killed: stopped trying to " + action + ". " + advice);
        }
    }
}
