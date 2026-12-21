package io.kestra.plugin.xcpng.host;

import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.RunnableTask;
import io.kestra.core.runners.RunContext;
import io.kestra.plugin.xcpng.AbstractXoAsyncTask;
import io.kestra.plugin.xcpng.XoActions;
import io.kestra.plugin.xcpng.XoTaskOutput;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.ToString;
import lombok.experimental.SuperBuilder;
import tech.vates.xenorchestra.client.ApiClient;

@SuperBuilder
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
public abstract class AbstractHostAction extends AbstractXoAsyncTask implements RunnableTask<XoTaskOutput> {
    @Schema(title = "Host id", description = "Id (UUID) of the host.")
    @NotNull
    @PluginProperty(group = "main")
    private Property<String> hostId;

    // the XO action name: `enable` or `disable`
    protected abstract String action();

    // null for an action without a request body
    protected Object body(RunContext runContext) throws Exception {
        return null;
    }

    @Override
    public XoTaskOutput run(RunContext runContext) throws Exception {
        var rHostId = runContext.render(hostId).as(String.class).orElseThrow(() -> new IllegalArgumentException("'hostId' is required"));
        var rBody = body(runContext);

        try (var client = connect(runContext)) {
            // the SDK's enable() and disable() would drop the Location fallback for the task id
            var taskId = XoActions.postForTaskId(client, action() + " host " + rHostId, "/hosts/" + ApiClient.urlEncode(rHostId) + "/actions/" + action(), rBody);
            var result = await(runContext, client, taskId);

            return XoTaskOutput.builder().taskId(result.taskId()).status(result.status()).build();
        }
    }
}
