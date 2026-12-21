package io.kestra.plugin.xcpng.snapshot;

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
    title = "Delete a VM snapshot",
    description = """
        Deletes a VM snapshot (`DELETE /vm-snapshots/{id}`). The call is synchronous.

        Required XO permission: administer the snapshot."""
)
@Plugin(
    examples = {
        @Example(
            title = "Delete a VM snapshot",
            full = true,
            code = """
                id: xcpng_delete_snapshot
                namespace: company.team

                tasks:
                  - id: delete
                    type: io.kestra.plugin.xcpng.snapshot.DeleteVmSnapshot
                    url: https://xo.example.org
                    token: "{{ secret('XO_TOKEN') }}"
                    snapshotId: 7d1c6a52-3b0e-4c93-a0a4-5c1e6f8d2b11
                """
        )
    }
)
public class DeleteVmSnapshot extends AbstractXoTask implements RunnableTask<VoidOutput> {
    @Schema(title = "Snapshot id", description = "Id of the snapshot to delete.")
    @NotNull
    @PluginProperty(group = "main")
    private Property<String> snapshotId;

    @Override
    public VoidOutput run(RunContext runContext) throws Exception {
        var rSnapshotId = runContext.render(snapshotId).as(String.class).orElseThrow(() -> new IllegalArgumentException("'snapshotId' is required"));

        try (var client = connect(runContext)) {
            XoErrors.run("delete snapshot " + rSnapshotId, () -> client.vms().deleteVmSnapshot(rSnapshotId));
            runContext.logger().info("Deleted snapshot {}", rSnapshotId);
            return null;
        }
    }
}
