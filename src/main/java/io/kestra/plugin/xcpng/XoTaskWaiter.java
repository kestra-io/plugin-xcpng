package io.kestra.plugin.xcpng;

import org.slf4j.Logger;
import tech.vates.xenorchestra.client.ApiClient;
import tech.vates.xenorchestra.client.ApiException;

import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.Map;
import java.util.function.BooleanSupplier;

/**
 * Long-polls {@code GET /tasks/{id}?wait=true} until the task is terminal or the overall timeout
 * expires. An XO that is unreachable, or answers 502, 503 or 504, is retried with a growing pause for up to
 * {@link #OUTAGE_TOLERANCE} without a break ({@link #untilFirstAnswer} shortens it while XO has never answered).
 * {@code sync=true} is deliberately not used: it would leave no task id to abort on kill.
 * The task is read as raw JSON because XO's {@code result} is not always an object.
 */
public final class XoTaskWaiter {
    // also bounds how long a kill can go unnoticed while a long-poll is pending
    static final Duration MAX_POLL = Duration.ofSeconds(10);
    static final Duration DEFAULT_PAUSE = Duration.ofSeconds(1);
    static final Duration OUTAGE_TOLERANCE = Duration.ofMinutes(5);
    public static final Duration FIRST_ANSWER_TOLERANCE = Duration.ofSeconds(30);
    static final Duration MAX_OUTAGE_PAUSE = Duration.ofSeconds(30);
    // how often a pause between two retries looks for a kill
    private static final Duration KILL_CHECK = Duration.ofMillis(250);

    private final XoClient client;
    private final Logger logger;
    private final Duration pause;
    private final BooleanSupplier cancelled;
    private final Duration outageTolerance;
    private final Duration firstAnswerTolerance;

    public XoTaskWaiter(XoClient client, Logger logger) {
        this(client, logger, DEFAULT_PAUSE, () -> false);
    }

    public XoTaskWaiter(XoClient client, Logger logger, BooleanSupplier cancelled) {
        this(client, logger, DEFAULT_PAUSE, cancelled);
    }

    XoTaskWaiter(XoClient client, Logger logger, Duration pause) {
        this(client, logger, pause, () -> false);
    }

    // only tests shorten the outage tolerance
    XoTaskWaiter(XoClient client, Logger logger, Duration pause, Duration outageTolerance) {
        this(client, logger, pause, () -> false, outageTolerance);
    }

    private XoTaskWaiter(XoClient client, Logger logger, Duration pause, BooleanSupplier cancelled) {
        this(client, logger, pause, cancelled, OUTAGE_TOLERANCE);
    }

    private XoTaskWaiter(XoClient client, Logger logger, Duration pause, BooleanSupplier cancelled, Duration outageTolerance) {
        this(client, logger, pause, cancelled, outageTolerance, outageTolerance);
    }

    private XoTaskWaiter(XoClient client, Logger logger, Duration pause, BooleanSupplier cancelled, Duration outageTolerance, Duration firstAnswerTolerance) {
        this.client = client;
        this.logger = logger;
        this.pause = pause;
        this.cancelled = cancelled;
        this.outageTolerance = outageTolerance;
        this.firstAnswerTolerance = firstAnswerTolerance;
    }

    /**
     * For a wait whose polls are the first calls to XO: until XO answers once, connection failures are only tolerated for
     * {@code tolerance}, so that a wrong {@code url} is reported early. A gateway error counts as an answer.
     */
    public XoTaskWaiter untilFirstAnswer(Duration tolerance) {
        return new XoTaskWaiter(client, logger, pause, cancelled, outageTolerance, tolerance);
    }

    public static final class TimeoutException extends IllegalStateException {
        private final boolean unreachable;

        TimeoutException(String message, boolean unreachable) {
            super(message);
            this.unreachable = unreachable;
        }

        /** True when the wait ran out while XO could not be polled: the state of the task is unknown. */
        public boolean isUnreachable() {
            return unreachable;
        }
    }

    public XoTaskResult await(String taskId, Duration timeout) throws InterruptedException {
        var result = awaitEnd(taskId, timeout);
        if (!"success".equals(result.status())) {
            throw new IllegalStateException(
                "Xen Orchestra task '" + taskId + "' ended with status '" + result.status() + "': " + XoErrors.withXapiHint(errorMessage(result.result()))
            );
        }
        return result;
    }

    public static boolean isEnded(String status) {
        return status.equals("success") || status.equals("failure") || status.equals("interrupted");
    }

    public String status(String taskId) throws ApiException {
        var reply = XoActions.checked(XoActions.send(client, "GET", "/tasks/" + ApiClient.urlEncode(taskId), null));
        return XoActions.parse(client, reply.body()).path("status").asText(XoTaskResult.PENDING);
    }

    public XoTaskResult awaitEnd(String taskId, Duration timeout) throws InterruptedException {
        var deadline = System.nanoTime() + timeout.toNanos();
        // the current outage: null when the last poll got through
        String failure = null;
        var outageStart = 0L;
        var outagePause = pause;
        var answered = false;
        // the tolerance named by the last warning
        Duration announced = null;

        while (true) {
            var remaining = Duration.ofNanos(deadline - System.nanoTime());
            if (remaining.isZero() || remaining.isNegative()) {
                var waited = "Timed out after " + timeout + " waiting for Xen Orchestra task '" + taskId + "'";
                var next = "use io.kestra.plugin.xcpng.task.WaitForTask with this taskId to keep waiting, or task.AbortTask to cancel it.";
                throw new TimeoutException(
                    failure == null
                        ? waited + ". The task is still running on XO: " + next
                        : waited + ". The last poll failed: " + failure + " The task may still be running on XO: " + next,
                    failure != null
                );
            }

            var pollTimeout = remaining.compareTo(MAX_POLL) < 0 ? remaining : MAX_POLL;

            XoActions.Reply reply;
            try {
                reply = XoActions.checked(XoActions.send(client, "GET", "/tasks/" + ApiClient.urlEncode(taskId) + "?wait=true", null, pollTimeout));
            } catch (ApiException e) {
                // the in-flight poll dies with a kill: that is not a connection failure to retry
                if (Thread.currentThread().isInterrupted()) {
                    throw new InterruptedException();
                }
                failIfCancelled(taskId);
                if (isLongPollTimeout(e)) {
                    // XO held a full long-poll, so it is back; one cut short by the deadline says nothing
                    if (pollTimeout.equals(MAX_POLL)) {
                        failure = null;
                    }
                    answered = true;
                    continue;
                }
                // the last poll before the deadline may be too short to open a connection: after an answer, that is no outage
                if (answered && pollTimeout.compareTo(MAX_POLL) < 0 && isConnectTimeout(e)) {
                    continue;
                }
                var translated = XoErrors.translate("get task " + taskId, e);
                if (!isOutage(e)) {
                    throw translated;
                }
                // something answers at that address
                answered |= e.getCode() != 0;
                var tolerance = answered ? outageTolerance : firstAnswerTolerance;
                var now = System.nanoTime();
                var left = Duration.ofNanos(deadline - now);
                if (failure == null) {
                    outageStart = now;
                    outagePause = pause;
                }
                if (failure == null || !tolerance.equals(announced)) {
                    announced = tolerance;
                    logger.warn("Cannot poll task {}, retrying for up to {}: {}", taskId, shortest(tolerance, left), translated.getMessage());
                } else {
                    logger.debug("Still cannot poll task {}: {}", taskId, translated.getMessage());
                }
                failure = translated.getMessage();
                var tolerated = tolerance.minusNanos(now - outageStart);
                if (!tolerated.isPositive()) {
                    throw new IllegalStateException(
                        failure + " Gave up after " + tolerance + " without an answer for task '" + taskId
                            + "', which may still be running on XO: check it before starting the action again."
                    );
                }
                pauseBeforeRetry(shortest(outagePause, shortest(tolerated, left)));
                failIfCancelled(taskId);
                outagePause = shortest(outagePause.multipliedBy(2), MAX_OUTAGE_PAUSE);
                continue;
            }

            answered = true;
            if (failure != null) {
                logger.info("Xen Orchestra answers again, still waiting for task {}", taskId);
                failure = null;
            }

            var json = XoActions.parse(client, reply.body());
            var status = json.path("status").asText(XoTaskResult.PENDING);
            var result = json.hasNonNull("result") ? client.apiClient().getObjectMapper().convertValue(json.get("result"), Object.class) : null;

            if (isEnded(status)) {
                return new XoTaskResult(taskId, status, result);
            }
            failIfCancelled(taskId);
            logger.debug("XO task {} is still {}", taskId, status);
            Thread.sleep(Math.min(pause.toMillis(), Math.max(remaining.toMillis(), 0)));
        }
    }

    // in slices, so that a long pause does not hold back a kill; an interruption ends it at once
    private void pauseBeforeRetry(Duration duration) throws InterruptedException {
        var end = System.nanoTime() + duration.toNanos();
        for (var left = duration; left.isPositive() && !cancelled.getAsBoolean(); left = Duration.ofNanos(end - System.nanoTime())) {
            Thread.sleep(shortest(left, KILL_CHECK));
        }
    }

    private static Duration shortest(Duration first, Duration second) {
        return first.compareTo(second) <= 0 ? first : second;
    }

    private static boolean isConnectTimeout(ApiException e) {
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            if (cause instanceof HttpConnectTimeoutException) {
                return true;
            }
        }
        return false;
    }

    // what a retry can fix: a gateway error or no connection at all, but not a certificate failure
    private static boolean isOutage(ApiException e) {
        var code = e.getCode();
        return code == 0 ? !XoErrors.isCertificateFailure(e) : code >= 502 && code <= 504;
    }

    // checked after the poll so that a task ended by a successful abort is reported with its own status
    private void failIfCancelled(String taskId) {
        if (cancelled.getAsBoolean()) {
            throw new IllegalStateException("Killed: stopped waiting for Xen Orchestra task '" + taskId + "', which may still be running on XO");
        }
    }

    private static String errorMessage(Object result) {
        return switch (result) {
            case Map<?, ?> map when map.get("message") != null -> map.get("message").toString();
            case Map<?, ?> map when map.isEmpty() -> "no error message reported by XO";
            case null -> "no error message reported by XO";
            default -> result.toString();
        };
    }

    /**
     * Only the long-poll read timeout is expected and retried; a connect timeout means XO is unreachable.
     */
    private static boolean isLongPollTimeout(ApiException e) {
        var timedOut = false;
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            if (cause instanceof HttpConnectTimeoutException) {
                return false;
            }
            timedOut |= cause instanceof HttpTimeoutException;
        }
        return timedOut;
    }
}
