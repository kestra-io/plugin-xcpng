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

/**
 * Base for tasks that start an XO action. XO answers 202 with a task id; this class optionally waits for it
 * and aborts it on the XO side when the Kestra execution is killed.
 */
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
            How long to wait for the XO task when `waitForCompletion` is `true`. Defaults to 30 minutes. When it expires the Kestra task fails but the XO task \
            keeps running: its `taskId` is logged. This is separate from the generic task `timeout`, which kills the Kestra task and aborts the XO task."""
    )
    @Builder.Default
    @PluginProperty(group = "execution")
    private Property<Duration> waitTimeout = Property.ofValue(Duration.ofMinutes(30));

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

    /**
     * Follows the XO task according to {@code waitForCompletion}. Registers the abort hook used by {@link #kill()} while waiting.
     */
    protected XoTaskResult await(RunContext runContext, XoClient client, String taskId) throws Exception {
        var logger = runContext.logger();
        if (taskId == null || taskId.isBlank()) {
            throw new IllegalStateException("Xen Orchestra did not return a task id for this action, so there is nothing to wait for.");
        }
        logger.info("Xen Orchestra task {} started", taskId);

        if (!runContext.render(waitForCompletion).as(Boolean.class).orElse(true)) {
            return XoTaskResult.pending(taskId);
        }

        var timeout = runContext.render(waitTimeout).as(Duration.class).orElse(Duration.ofMinutes(30));
        killable.set(() -> abort(client, taskId, logger));
        try {
            return new XoTaskWaiter(client, logger).await(taskId, timeout);
        } catch (IllegalStateException e) {
            logger.error("Xen Orchestra task {} did not complete: {}", taskId, e.getMessage());
            throw e;
        } finally {
            killable.set(null);
        }
    }

    /**
     * Implements {@code WorkerJobLifecycle#kill()} for the concrete {@code RunnableTask} subclasses.
     */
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
