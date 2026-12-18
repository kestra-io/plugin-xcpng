package io.kestra.plugin.xcpng;

import org.slf4j.Logger;
import tech.vates.xenorchestra.client.ApiException;
import tech.vates.xenorchestra.client.model.UnbrandXoTask;

import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.Map;

/**
 * Long-polls {@code GET /tasks/{id}?wait=true} until the task is terminal or the overall timeout
 * expires. {@code sync=true} is deliberately not used: it would leave no task id to abort on kill.
 */
public final class XoTaskWaiter {
    static final Duration MAX_POLL = Duration.ofSeconds(60);
    static final Duration DEFAULT_PAUSE = Duration.ofSeconds(1);

    private final XoClient client;
    private final Logger logger;
    private final Duration pause;

    public XoTaskWaiter(XoClient client, Logger logger) {
        this(client, logger, DEFAULT_PAUSE);
    }

    XoTaskWaiter(XoClient client, Logger logger, Duration pause) {
        this.client = client;
        this.logger = logger;
        this.pause = pause;
    }

    public XoTaskResult await(String taskId, Duration timeout) throws InterruptedException {
        var deadline = System.nanoTime() + timeout.toNanos();

        while (true) {
            var remaining = Duration.ofNanos(deadline - System.nanoTime());
            if (remaining.isZero() || remaining.isNegative()) {
                throw new IllegalStateException(
                    "Timed out after " + timeout + " waiting for Xen Orchestra task '" + taskId
                        + "'. The task is still running on XO: use io.kestra.plugin.xcpng.task.WaitForTask with this taskId to keep waiting, or task.AbortTask to cancel it."
                );
            }

            client.apiClient().setReadTimeout(remaining.compareTo(MAX_POLL) < 0 ? remaining : MAX_POLL);

            UnbrandXoTask task;
            try {
                task = client.tasks().getTask(taskId, true);
            } catch (ApiException e) {
                if (isReadTimeout(e)) {
                    continue;
                }
                throw XoErrors.translate("get task " + taskId, e);
            }

            var status = task.getStatus() == null ? XoTaskResult.PENDING : task.getStatus().getValue();
            var result = task.getResult() == null ? Map.<String, Object>of() : task.getResult();

            switch (status) {
                case "success" -> {
                    return new XoTaskResult(taskId, status, result);
                }
                case "failure", "interrupted" -> throw new IllegalStateException(
                    "Xen Orchestra task '" + taskId + "' ended with status '" + status + "': " + errorMessage(result)
                );
                default -> {
                    logger.debug("XO task {} is still {}", taskId, status);
                    Thread.sleep(Math.min(pause.toMillis(), Math.max(remaining.toMillis(), 0)));
                }
            }
        }
    }

    private static String errorMessage(Map<String, Object> result) {
        var message = result.get("message");
        return message != null ? message.toString() : (result.isEmpty() ? "no error message reported by XO" : result.toString());
    }

    private static boolean isReadTimeout(ApiException e) {
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            if (cause instanceof HttpTimeoutException) {
                return true;
            }
        }
        return false;
    }
}
