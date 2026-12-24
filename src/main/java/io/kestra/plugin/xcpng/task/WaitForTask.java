package io.kestra.plugin.xcpng.task;

import com.fasterxml.jackson.annotation.JsonIgnore;
import io.kestra.core.models.annotations.Example;
import io.kestra.core.models.annotations.Plugin;
import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.RunnableTask;
import io.kestra.core.runners.RunContext;
import io.kestra.plugin.xcpng.AbstractXoTask;
import io.kestra.plugin.xcpng.XoTaskOutput;
import io.kestra.plugin.xcpng.XoTaskWaiter;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import lombok.AccessLevel;
import lombok.Builder;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.ToString;
import lombok.experimental.SuperBuilder;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;

@SuperBuilder
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
@Schema(
    title = "Wait for a Xen Orchestra task",
    description = """
        Waits until the given Xen Orchestra task succeeds, and fails if it fails. Use it to pick up a task started with `waitForCompletion: false`. \
        Killing the Kestra task does not abort the XO task: use `io.kestra.plugin.xcpng.task.AbortTask` for that.

        Required XO permission: read access to the task."""
)
@Plugin(
    examples = {
        @Example(
            title = "Start a VM without waiting, then wait for the XO task",
            full = true,
            code = """
                id: xcpng_start_then_wait
                namespace: company.team

                tasks:
                  - id: start
                    type: io.kestra.plugin.xcpng.vm.StartVm
                    url: https://xo.example.org
                    token: "{{ secret('XO_TOKEN') }}"
                    vmId: 4ae9f9a5-1f2e-4f0b-9d2a-0f4f6c1d7a10
                    waitForCompletion: false

                  - id: wait
                    type: io.kestra.plugin.xcpng.task.WaitForTask
                    url: https://xo.example.org
                    token: "{{ secret('XO_TOKEN') }}"
                    taskId: "{{ outputs.start.taskId }}"
                    waitTimeout: PT10M
                """
        )
    }
)
public class WaitForTask extends AbstractXoTask implements RunnableTask<WaitForTask.Output> {
    @Schema(title = "XO task id", description = "Id of the Xen Orchestra task to wait for, usually `{{ outputs.<task>.taskId }}`.")
    @NotNull
    @PluginProperty(group = "main")
    private Property<String> taskId;

    @Schema(
        title = "Maximum wait",
        description = """
            How long to wait for the XO task. Defaults to 30 minutes. When it expires the Kestra task fails and the XO task keeps running. \
            An XO that is unreachable or answers `502`, `503` or `504` is retried for up to 5 minutes in a row before the task fails, \
            but until XO has answered once, a connection failure is only retried for 30 seconds, so that a wrong `url` fails early."""
    )
    @Builder.Default
    @PluginProperty(group = "execution")
    private Property<Duration> waitTimeout = Property.ofValue(Duration.ofMinutes(30));

    // only tests shorten it
    @JsonIgnore
    @Getter(AccessLevel.NONE)
    @EqualsAndHashCode.Exclude
    @ToString.Exclude
    private final transient AtomicReference<Duration> firstAnswerTolerance = new AtomicReference<>(XoTaskWaiter.FIRST_ANSWER_TOLERANCE);

    void firstAnswerTolerance(Duration tolerance) {
        firstAnswerTolerance.set(tolerance);
    }

    @Override
    public Output run(RunContext runContext) throws Exception {
        var rTaskId = runContext.render(taskId).as(String.class).orElseThrow(() -> new IllegalArgumentException("'taskId' is required"));
        var rTimeout = runContext.render(waitTimeout).as(Duration.class).orElse(Duration.ofMinutes(30));

        try (var client = connect(runContext)) {
            var waiter = new XoTaskWaiter(client, runContext.logger()).untilFirstAnswer(firstAnswerTolerance.get());
            var result = waiter.await(rTaskId, rTimeout);

            return Output.builder()
                .taskId(result.taskId())
                .status(result.status())
                .result(result.result())
                .build();
        }
    }

    @SuperBuilder
    @Getter
    public static class Output extends XoTaskOutput {
        @Schema(title = "XO task result", description = "Result reported by Xen Orchestra for the finished task: an object, or a plain value such as the id of the created object.")
        private final Object result;
    }
}
