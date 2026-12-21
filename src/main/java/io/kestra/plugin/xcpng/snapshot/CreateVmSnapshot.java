package io.kestra.plugin.xcpng.snapshot;

import io.kestra.core.models.annotations.Example;
import io.kestra.core.models.annotations.Plugin;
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
import tech.vates.xenorchestra.client.model.SnapshotVmRequest;

@SuperBuilder
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
@Schema(
    title = "Create a VM snapshot",
    description = """
        Takes a snapshot of a VM. With `waitForCompletion`, the task returns the `snapshotId`, which `RevertVmSnapshot` and `DeleteVmSnapshot` accept.

        Required XO permission: operate on the VM."""
)
@Plugin(
    examples = {
        @Example(
            title = "Snapshot a VM before a change",
            full = true,
            code = """
                id: xcpng_create_snapshot
                namespace: company.team

                tasks:
                  - id: snapshot
                    type: io.kestra.plugin.xcpng.snapshot.CreateVmSnapshot
                    url: https://xo.example.org
                    token: "{{ secret('XO_TOKEN') }}"
                    vmId: 4ae9f9a5-1f2e-4f0b-9d2a-0f4f6c1d7a10
                    nameLabel: "before-change-{{ execution.id }}"
                """
        )
    }
)
public class CreateVmSnapshot extends AbstractXoAsyncTask implements RunnableTask<CreateVmSnapshot.Output> {
    @Schema(title = "VM id", description = "Id of the VM to snapshot.")
    @NotNull
    @PluginProperty(group = "main")
    private Property<String> vmId;

    @Schema(title = "Snapshot name", description = "Name label of the snapshot. Defaults to the name chosen by XO.")
    @PluginProperty(group = "main")
    private Property<String> nameLabel;

    @Override
    public Output run(RunContext runContext) throws Exception {
        var rVmId = runContext.render(vmId).as(String.class).orElseThrow(() -> new IllegalArgumentException("'vmId' is required"));
        var request = new SnapshotVmRequest().nameLabel(runContext.render(nameLabel).as(String.class).orElse(null));

        try (var client = connect(runContext)) {
            var taskId = XoActions.postForTaskId(client, "snapshot VM " + rVmId, "/vms/" + ApiClient.urlEncode(rVmId) + "/actions/snapshot", request);
            var result = await(runContext, client, taskId);

            return Output.builder().taskId(result.taskId()).status(result.status()).snapshotId(result.resultId()).build();
        }
    }

    @SuperBuilder
    @Getter
    public static class Output extends XoTaskOutput {
        @Schema(title = "Snapshot id", description = "Id of the created snapshot. Empty when `waitForCompletion` is `false`.")
        private final String snapshotId;
    }
}
