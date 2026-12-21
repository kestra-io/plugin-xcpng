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
 * expires. {@code sync=true} is deliberately not used: it would leave no task id to abort on kill.
 * The task is read as raw JSON because XO's {@code result} is not always an object.
 */
public final class XoTaskWaiter {
    // also bounds how long a kill can go unnoticed while a long-poll is pending
    static final Duration MAX_POLL = Duration.ofSeconds(10);
    static final Duration DEFAULT_PAUSE = Duration.ofSeconds(1);
    static final int MAX_CONNECTION_FAILURES = 3;

    private final XoClient client;
    private final Logger logger;
    private final Duration pause;
    private final BooleanSupplier cancelled;

    public XoTaskWaiter(XoClient client, Logger logger) {
        this(client, logger, DEFAULT_PAUSE, () -> false);
    }

    public XoTaskWaiter(XoClient client, Logger logger, BooleanSupplier cancelled) {
        this(client, logger, DEFAULT_PAUSE, cancelled);
    }

    XoTaskWaiter(XoClient client, Logger logger, Duration pause) {
        this(client, logger, pause, () -> false);
    }

    private XoTaskWaiter(XoClient client, Logger logger, Duration pause, BooleanSupplier cancelled) {
        this.client = client;
        this.logger = logger;
        this.pause = pause;
        this.cancelled = cancelled;
    }

    public static final class TimeoutException extends IllegalStateException {
        TimeoutException(String message) {
            super(message);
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
        var connectionFailures = 0;

        while (true) {
            var remaining = Duration.ofNanos(deadline - System.nanoTime());
            if (remaining.isZero() || remaining.isNegative()) {
                throw new TimeoutException(
                    "Timed out after " + timeout + " waiting for Xen Orchestra task '" + taskId
                        + "'. The task is still running on XO: use io.kestra.plugin.xcpng.task.WaitForTask with this taskId to keep waiting, or task.AbortTask to cancel it."
                );
            }

            client.apiClient().setReadTimeout(remaining.compareTo(MAX_POLL) < 0 ? remaining : MAX_POLL);

            XoActions.Reply reply;
            try {
                reply = XoActions.checked(XoActions.send(client, "GET", "/tasks/" + ApiClient.urlEncode(taskId) + "?wait=true", null));
                connectionFailures = 0;
            } catch (ApiException e) {
                // the in-flight poll dies with a kill: that is not a connection failure to retry
                if (Thread.currentThread().isInterrupted()) {
                    throw new InterruptedException();
                }
                failIfCancelled(taskId);
                if (isLongPollTimeout(e)) {
                    continue;
                }
                if (e.getCode() == 0 && ++connectionFailures <= MAX_CONNECTION_FAILURES) {
                    logger.warn("Connection to Xen Orchestra failed while waiting for task {} ({}/{}), retrying", taskId, connectionFailures, MAX_CONNECTION_FAILURES);
                    Thread.sleep(pause.toMillis());
                    continue;
                }
                throw XoErrors.translate("get task " + taskId, e);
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
