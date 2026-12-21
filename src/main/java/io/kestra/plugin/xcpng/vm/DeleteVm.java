package io.kestra.plugin.xcpng.vm;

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
    title = "Delete a VM",
    description = """
        Deletes a VM (`DELETE /vms/{id}`). The call is synchronous. Deleting is irreversible and the VM must usually be halted first (see `StopVm`).

        Required XO permission: administer the VM."""
)
@Plugin(
    examples = {
        @Example(
            title = "Delete a VM",
            full = true,
            code = """
                id: xcpng_delete_vm
                namespace: company.team

                tasks:
                  - id: delete
                    type: io.kestra.plugin.xcpng.vm.DeleteVm
                    url: https://xo.example.org
                    token: "{{ secret('XO_TOKEN') }}"
                    vmId: 4ae9f9a5-1f2e-4f0b-9d2a-0f4f6c1d7a10
                """
        )
    }
)
public class DeleteVm extends AbstractXoTask implements RunnableTask<VoidOutput> {
    @Schema(title = "VM id", description = "Id (UUID) of the virtual machine to delete.")
    @NotNull
    @PluginProperty(group = "main")
    private Property<String> vmId;

    @Override
    public VoidOutput run(RunContext runContext) throws Exception {
        var rVmId = runContext.render(vmId).as(String.class).orElseThrow(() -> new IllegalArgumentException("'vmId' is required"));

        try (var client = connect(runContext)) {
            XoErrors.run("delete VM " + rVmId, () -> client.vms().deleteVm(rVmId));
            runContext.logger().info("Deleted VM {}", rVmId);
            return null;
        }
    }
}
