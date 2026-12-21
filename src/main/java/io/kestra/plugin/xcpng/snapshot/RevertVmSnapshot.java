package io.kestra.plugin.xcpng.snapshot;

import io.kestra.core.models.annotations.Example;
import io.kestra.core.models.annotations.Plugin;
import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.RunnableTask;
import io.kestra.core.runners.RunContext;
import io.kestra.plugin.xcpng.AbstractXoAsyncTask;
import io.kestra.plugin.xcpng.XoErrors;
import io.kestra.plugin.xcpng.XoTaskOutput;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import lombok.Builder;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.ToString;
import lombok.experimental.SuperBuilder;
import tech.vates.xenorchestra.client.model.RevertSnapshotVmRequest;

@SuperBuilder
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
@Schema(
    title = "Revert a VM to a snapshot",
    description = """
        Reverts a VM to one of its snapshots (`revert_snapshot`). The VM state is lost unless `snapshotBefore` is `true`.

        Required XO permission: operate on the VM."""
)
@Plugin(
    examples = {
        @Example(
            title = "Roll back a VM to a snapshot, keeping its current state in a new snapshot",
            full = true,
            code = """
                id: xcpng_revert_snapshot
                namespace: company.team

                tasks:
                  - id: revert
                    type: io.kestra.plugin.xcpng.snapshot.RevertVmSnapshot
                    url: https://xo.example.org
                    token: "{{ secret('XO_TOKEN') }}"
                    vmId: 4ae9f9a5-1f2e-4f0b-9d2a-0f4f6c1d7a10
                    snapshotId: 7d1c6a52-3b0e-4c93-a0a4-5c1e6f8d2b11
                    snapshotBefore: true
                """
        )
    }
)
public class RevertVmSnapshot extends AbstractXoAsyncTask implements RunnableTask<XoTaskOutput> {
    @Schema(title = "VM id", description = "Id of the VM to revert.")
    @NotNull
    @PluginProperty(group = "main")
    private Property<String> vmId;

    @Schema(title = "Snapshot id", description = "Id of the snapshot to revert to.")
    @NotNull
    @PluginProperty(group = "main")
    private Property<String> snapshotId;

    @Schema(title = "Snapshot before revert", description = "Take a snapshot of the current state before reverting. Defaults to `false`.")
    @Builder.Default
    @PluginProperty(group = "advanced")
    private Property<Boolean> snapshotBefore = Property.ofValue(false);

    @Override
    public XoTaskOutput run(RunContext runContext) throws Exception {
        var rVmId = runContext.render(vmId).as(String.class).orElseThrow(() -> new IllegalArgumentException("'vmId' is required"));
        var request = new RevertSnapshotVmRequest()
            .snapshotId(runContext.render(snapshotId).as(String.class).orElseThrow(() -> new IllegalArgumentException("'snapshotId' is required")))
            .snapshotBefore(runContext.render(snapshotBefore).as(Boolean.class).orElse(false));

        try (var client = connect(runContext)) {
            var response = XoErrors.call("revert VM " + rVmId, () -> client.vms().revertSnapshotVm(rVmId, request, null));
            var result = await(runContext, client, response == null ? null : response.getTaskId());

            return XoTaskOutput.builder().taskId(result.taskId()).status(result.status()).build();
        }
    }
}
