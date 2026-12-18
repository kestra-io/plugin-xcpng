package io.kestra.plugin.xcpng.vm;

import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.RunnableTask;
import io.kestra.core.runners.RunContext;
import io.kestra.plugin.xcpng.AbstractXoAsyncTask;
import io.kestra.plugin.xcpng.XoErrors;
import io.kestra.plugin.xcpng.XoTaskOutput;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.ToString;
import lombok.experimental.SuperBuilder;
import tech.vates.xenorchestra.client.ApiException;
import tech.vates.xenorchestra.client.api.VmsApi;
import tech.vates.xenorchestra.client.model.CreateActionReturnTypeVoid;

/**
 * Base for the VM power and lifecycle actions, which all post to {@code /vms/{id}/actions/<action>} and return a task id.
 */
@SuperBuilder
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
public abstract class AbstractVmAction extends AbstractXoAsyncTask implements RunnableTask<XoTaskOutput> {
    @Schema(title = "VM id", description = "Id (UUID) of the virtual machine.")
    @NotNull
    @PluginProperty(group = "main")
    private Property<String> vmId;

    @FunctionalInterface
    protected interface VmCall {
        CreateActionReturnTypeVoid call(VmsApi api, String vmId) throws ApiException;
    }

    /**
     * Renders the task-specific properties and returns the SDK call to make.
     */
    protected abstract VmCall prepare(RunContext runContext) throws Exception;

    @Override
    public XoTaskOutput run(RunContext runContext) throws Exception {
        var rVmId = runContext.render(vmId).as(String.class).orElseThrow(() -> new IllegalArgumentException("'vmId' is required"));
        var call = prepare(runContext);

        var client = connect(runContext);
        var response = XoErrors.call(getClass().getSimpleName() + " " + rVmId, () -> call.call(client.vms(), rVmId));
        var result = await(runContext, client, response == null ? null : response.getTaskId());

        return XoTaskOutput.builder().taskId(result.taskId()).status(result.status()).build();
    }
}
