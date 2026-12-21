package io.kestra.plugin.xcpng;

import com.fasterxml.jackson.annotation.JsonIgnore;
import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.property.Property;
import io.kestra.core.runners.RunContext;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AccessLevel;
import lombok.Builder;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.ToString;
import lombok.experimental.SuperBuilder;
import org.slf4j.Logger;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

@SuperBuilder
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
public abstract class AbstractXoAsyncTask extends AbstractXoTask {
    @Schema(
        title = "Wait for the XO task to finish",
        description = """
            When `true` (default), the task waits until the XO task succeeds and fails if it fails. When `false`, it returns immediately with the `taskId` \
            and the status `pending`, so a later `io.kestra.plugin.xcpng.task.WaitForTask` can pick it up."""
    )
    @Builder.Default
    @PluginProperty(group = "execution")
    private Property<Boolean> waitForCompletion = Property.ofValue(true);

    @Schema(
        title = "Maximum wait for the XO task",
        description = """
            How long to wait for the XO task when `waitForCompletion` is `true`. Defaults to 30 minutes (2 hours for `RunBackupJob`). When it expires the Kestra task fails but the XO task \
            keeps running: its `taskId` is logged. This is separate from the generic task `timeout`, which kills the Kestra task and aborts the XO task."""
    )
    @PluginProperty(group = "execution")
    private Property<Duration> waitTimeout;

    @JsonIgnore
    @Getter(AccessLevel.NONE)
    @EqualsAndHashCode.Exclude
    @ToString.Exclude
    private final transient AtomicReference<Runnable> killable = new AtomicReference<>();

    @JsonIgnore
    @Getter(AccessLevel.NONE)
    @EqualsAndHashCode.Exclude
    @ToString.Exclude
    private final transient AtomicBoolean isKilled = new AtomicBoolean(false);

    protected Duration defaultWaitTimeout() {
        return Duration.ofMinutes(30);
    }

    protected Duration renderedWaitTimeout(RunContext runContext) throws Exception {
        return runContext.render(waitTimeout).as(Duration.class).orElse(defaultWaitTimeout());
    }

    protected XoTaskResult await(RunContext runContext, XoClient client, String taskId) throws Exception {
        var wait = runContext.render(waitForCompletion).as(Boolean.class).orElse(true);
        var rTimeout = renderedWaitTimeout(runContext);
        return guarded(runContext, client, taskId, "Xen Orchestra task {} started", waiter -> wait ? waiter.await(taskId, rTimeout) : XoTaskResult.pending(taskId));
    }

    /**
     * Waits for a task to end without judging its status, so that the caller can build its own error message.
     * A kill while waiting aborts this task. It is for a task the plugin did not create itself, hence the log wording.
     */
    protected XoTaskResult awaitEnded(RunContext runContext, XoClient client, String taskId, Duration timeout) throws Exception {
        return guarded(runContext, client, taskId, "Waiting for Xen Orchestra task {}", waiter -> waiter.awaitEnd(taskId, timeout));
    }

    @FunctionalInterface
    private interface Waiting {
        XoTaskResult run(XoTaskWaiter waiter) throws Exception;
    }

    private XoTaskResult guarded(RunContext runContext, XoClient client, String taskId, String logMessage, Waiting waiting) throws Exception {
        var logger = runContext.logger();
        if (taskId == null || taskId.isBlank()) {
            throw new IllegalStateException("Xen Orchestra did not return a task id for this action, so there is nothing to wait for.");
        }
        logger.info(logMessage, taskId);

        // the once-guard keeps a kill() racing with the check below from aborting twice
        var aborted = new AtomicBoolean(false);
        Runnable abortOnce = () -> {
            if (aborted.compareAndSet(false, true)) {
                abort(client, taskId, logger);
            }
        };
        killable.set(abortOnce);
        try {
            // a kill that landed while the action was being posted had no task to abort yet
            if (isKilled.get()) {
                abortOnce.run();
                throw new IllegalStateException("Killed: Xen Orchestra task " + taskId + " was asked to abort");
            }
            return waiting.run(new XoTaskWaiter(client, logger));
        } finally {
            killable.set(null);
        }
    }

    public void kill() {
        if (isKilled.compareAndSet(false, true)) {
            var abort = killable.get();
            if (abort != null) {
                abort.run();
            }
        }
    }

    private static void abort(XoClient client, String taskId, Logger logger) {
        try {
            client.tasks().abortTask(taskId, null);
            logger.info("Aborted Xen Orchestra task {}", taskId);
        } catch (Exception e) {
            // a 404 means the task already finished; anything else is best effort during a kill
            logger.warn("Could not abort Xen Orchestra task {}: {}", taskId, e.getMessage());
        }
    }
}
