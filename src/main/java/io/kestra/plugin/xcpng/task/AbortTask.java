package io.kestra.plugin.xcpng.task;

import io.kestra.core.models.annotations.Example;
import io.kestra.core.models.annotations.Plugin;
import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.RunnableTask;
import io.kestra.core.runners.RunContext;
import io.kestra.plugin.xcpng.AbstractXoTask;
import io.kestra.plugin.xcpng.XoErrors;
import io.kestra.plugin.xcpng.XoTaskResult;
import io.kestra.plugin.xcpng.XoTaskWaiter;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import lombok.Builder;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.ToString;
import lombok.experimental.SuperBuilder;
import tech.vates.xenorchestra.client.ApiException;

import java.time.Duration;

@SuperBuilder
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
@Schema(
    title = "Abort a Xen Orchestra task",
    description = """
        Asks Xen Orchestra to abort a running task, then waits for it to settle. The task succeeds only when the XO task ends as `interrupted`, and fails at once when the XO task had already ended. XO may ignore aborts on some REST API actions (for example a full VM copy): the XO task then keeps running or ends as `success`, and this task fails to say so.

        Required XO permission: write access to the task."""
)
@Plugin(
    examples = {
        @Example(
            title = "Abort a running XO task",
            full = true,
            code = """
                id: xcpng_abort_task
                namespace: company.team

                tasks:
                  - id: abort
                    type: io.kestra.plugin.xcpng.task.AbortTask
                    url: https://xo.example.org
                    token: "{{ secret('XO_TOKEN') }}"
                    taskId: 0mj1c2d3e4f
                """
        )
    }
)
public class AbortTask extends AbstractXoTask implements RunnableTask<AbortTask.Output> {
    @Schema(title = "XO task id", description = "Id of the Xen Orchestra task to abort.")
    @NotNull
    @PluginProperty(group = "main")
    private Property<String> taskId;

    @Schema(
        title = "Maximum wait for the abort",
        description = "How long to wait for the XO task to end after the abort request. Defaults to 1 minute."
    )
    @Builder.Default
    @PluginProperty(group = "execution")
    private Property<Duration> waitTimeout = Property.ofValue(Duration.ofMinutes(1));

    @Override
    public Output run(RunContext runContext) throws Exception {
        var rTaskId = runContext.render(taskId).as(String.class).orElseThrow(() -> new IllegalArgumentException("'taskId' is required"));
        var rTimeout = runContext.render(waitTimeout).as(Duration.class).orElse(Duration.ofMinutes(1));

        var client = connect(runContext);
        var waiter = new XoTaskWaiter(client, runContext.logger());
        try {
            // XO accepts an abort on a task that already ended and leaves its status unchanged
            var current = waiter.status(rTaskId);
            if (XoTaskWaiter.isEnded(current)) {
                throw new IllegalStateException(
                    "Xen Orchestra task '" + rTaskId + "' already ended as '" + current + "' before the abort request, so there is nothing to abort."
                );
            }
            client.tasks().abortTask(rTaskId, null);
        } catch (ApiException e) {
            if (e.getCode() == 404 || e.getCode() == 409) {
                throw new IllegalStateException(
                    "Xen Orchestra task '" + rTaskId + "' cannot be aborted (HTTP " + e.getCode() + "): the id is wrong, or the task ended and was purged."
                );
            }
            throw XoErrors.translate("abort task " + rTaskId, e);
        }
        runContext.logger().info("Abort requested for Xen Orchestra task {}", rTaskId);

        XoTaskResult result;
        try {
            result = waiter.awaitEnd(rTaskId, rTimeout);
        } catch (XoTaskWaiter.TimeoutException e) {
            throw new IllegalStateException(
                "Abort was requested for Xen Orchestra task '" + rTaskId + "' but it is still running after " + rTimeout
                    + ": XO did not honor the abort, or did not finish in time. Check the task in Xen Orchestra, or use WaitForTask to keep waiting."
            );
        }
        if (!"interrupted".equals(result.status())) {
            throw new IllegalStateException(
                "Abort was requested for Xen Orchestra task '" + rTaskId + "' but it ended as '" + result.status()
                    + "': XO did not honor the abort (it ignores it on some REST API actions), or the task finished before the abort took effect."
            );
        }
        return Output.builder().taskId(rTaskId).status(result.status()).build();
    }

    @Builder
    @Getter
    public static class Output implements io.kestra.core.models.tasks.Output {
        @Schema(title = "XO task id", description = "Id of the Xen Orchestra task that was aborted.")
        private final String taskId;

        @Schema(title = "XO task status", description = "Final status of the XO task. Always `interrupted`: any other end state fails the Kestra task.")
        private final String status;
    }
}
