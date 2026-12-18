package io.kestra.plugin.xcpng.task;

import io.kestra.core.models.annotations.Example;
import io.kestra.core.models.annotations.Plugin;
import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.RunnableTask;
import io.kestra.core.models.tasks.VoidOutput;
import io.kestra.core.runners.RunContext;
import io.kestra.plugin.xcpng.AbstractXoTask;
import io.kestra.plugin.xcpng.XoErrors;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.ToString;
import lombok.experimental.SuperBuilder;

@SuperBuilder
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
@Schema(
    title = "Abort a Xen Orchestra task",
    description = """
        Asks Xen Orchestra to abort a running task. Not every XO task can be aborted: the request is accepted and the task ends as `interrupted` when it can.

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
public class AbortTask extends AbstractXoTask implements RunnableTask<VoidOutput> {
    @Schema(title = "XO task id", description = "Id of the Xen Orchestra task to abort.")
    @NotNull
    @PluginProperty(group = "main")
    private Property<String> taskId;

    @Override
    public VoidOutput run(RunContext runContext) throws Exception {
        var rTaskId = runContext.render(taskId).as(String.class).orElseThrow(() -> new IllegalArgumentException("'taskId' is required"));

        var client = connect(runContext);
        XoErrors.call("abort task " + rTaskId, () -> client.tasks().abortTask(rTaskId, null));
        runContext.logger().info("Abort requested for Xen Orchestra task {}", rTaskId);
        return null;
    }
}
