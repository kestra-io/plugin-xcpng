package io.kestra.plugin.xcpng.host;

import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.RunnableTask;
import io.kestra.core.runners.RunContext;
import io.kestra.plugin.xcpng.AbstractXoAsyncTask;
import io.kestra.plugin.xcpng.XoActions;
import io.kestra.plugin.xcpng.XoClient;
import io.kestra.plugin.xcpng.XoErrors;
import io.kestra.plugin.xcpng.XoTaskOutput;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.ToString;
import lombok.experimental.SuperBuilder;
import tech.vates.xenorchestra.client.ApiClient;
import tech.vates.xenorchestra.client.ApiException;

import java.time.Duration;

@SuperBuilder
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
public abstract class AbstractHostAction extends AbstractXoAsyncTask implements RunnableTask<AbstractHostAction.Output> {
    private static final Duration STATE_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration STATE_INTERVAL = Duration.ofMillis(500);

    @Schema(title = "Host id", description = "Id (UUID) of the host.")
    @NotNull
    @PluginProperty(group = "main")
    private Property<String> hostId;

    // the XO action name: `enable` or `disable`
    protected abstract String action();

    // the value of the host's `enabled` once the action is done
    protected abstract boolean enabledAfter();

    // null for an action without a request body
    protected Object body(RunContext runContext) throws Exception {
        return null;
    }

    @Override
    public Output run(RunContext runContext) throws Exception {
        var rHostId = runContext.render(hostId).as(String.class).orElseThrow(() -> new IllegalArgumentException("'hostId' is required"));
        var rBody = body(runContext);

        try (var client = connect(runContext)) {
            // the SDK's enable() and disable() would drop the Location fallback for the task id
            var taskId = XoActions.postForTaskId(client, action() + " host " + rHostId, "/hosts/" + ApiClient.urlEncode(rHostId) + "/actions/" + action(), rBody);
            var result = await(runContext, client, taskId);
            var enabled = "success".equals(result.status()) ? awaitHostState(runContext, client, rHostId) : null;

            return Output.builder().taskId(result.taskId()).status(result.status()).enabled(enabled).build();
        }
    }

    // XO ends the task before its own view of the host is refreshed: wait, bounded, so that a following task reads the new value.
    // Never fails, as the XO task succeeded. Returns the last value read, or null.
    private Boolean awaitHostState(RunContext runContext, XoClient client, String hostId) throws InterruptedException {
        var deadline = System.nanoTime() + STATE_TIMEOUT.toNanos();
        var path = "/hosts/" + ApiClient.urlEncode(hostId) + "?fields=enabled";
        Boolean enabled = null;
        String error = null;
        while (!killRequested()) {
            var left = Duration.ofNanos(deadline - System.nanoTime());
            if (!left.isPositive()) {
                runContext.logger().warn(
                    "The XO task succeeded but Xen Orchestra still does not show host {} with enabled={} after {} ({}): a following task may read a stale value",
                    hostId, enabledAfter(), STATE_TIMEOUT, error != null ? "last error: " + error : "last value: " + enabled
                );
                break;
            }
            try {
                enabled = XoActions.getObject(client, path, left).get("enabled") instanceof Boolean value ? value : null;
                error = null;
                if (Boolean.valueOf(enabledAfter()).equals(enabled)) {
                    break;
                }
            } catch (ApiException e) {
                error = XoErrors.translate("read host " + hostId, e).getMessage();
                var code = e.getCode();
                // the same request would be refused again
                if (code >= 400 && code < 500 && code != 408 && code != 429) {
                    runContext.logger().warn(
                        "The XO task succeeded but host {} cannot be read to check that it shows enabled={}, so `enabled` is left empty: {}",
                        hostId, enabledAfter(), error
                    );
                    return null;
                }
            } catch (IllegalStateException e) {
                error = e.getMessage();
            }
            Thread.sleep(STATE_INTERVAL);
        }
        return enabled;
    }

    @SuperBuilder
    @Getter
    public static class Output extends XoTaskOutput {
        @Schema(
            title = "Whether the host is enabled",
            description = """
                `enabled` as Xen Orchestra reports it after the action: `true` after `EnableHost`, `false` after `DisableHost`. The other value means XO had not refreshed it after 10 seconds. \
                Empty with `waitForCompletion: false`, or if the host could not be read."""
        )
        private final Boolean enabled;
    }
}
