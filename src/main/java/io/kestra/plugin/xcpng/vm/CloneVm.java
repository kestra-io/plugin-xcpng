package io.kestra.plugin.xcpng.vm;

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
import lombok.Builder;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.ToString;
import lombok.experimental.SuperBuilder;
import tech.vates.xenorchestra.client.ApiClient;
import tech.vates.xenorchestra.client.model.CloneVmRequest;
import tech.vates.xenorchestra.client.model.CloneVmRequestAnyOf;
import tech.vates.xenorchestra.client.model.CloneVmRequestAnyOf1;

@SuperBuilder
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
@Schema(
    title = "Clone a VM",
    description = """
        Clones a VM, which must be halted: XO answers `VM_BAD_POWER_STATE` on a running one. Without `srId` the clone is a fast copy-on-write clone (`fast: true` by default). With `srId` it is a full copy of the disks to that storage repository, optionally compressed.

        Required XO permission: read the source VM and create VMs on the target storage repository."""
)
@Plugin(
    examples = {
        @Example(
            title = "Fast clone of a VM",
            full = true,
            code = """
                id: xcpng_clone_vm
                namespace: company.team

                tasks:
                  - id: clone
                    type: io.kestra.plugin.xcpng.vm.CloneVm
                    url: https://xo.example.org
                    token: "{{ secret('XO_TOKEN') }}"
                    vmId: 4ae9f9a5-1f2e-4f0b-9d2a-0f4f6c1d7a10
                    nameLabel: web-01-clone
                """
        )
    }
)
public class CloneVm extends AbstractXoAsyncTask implements RunnableTask<CloneVm.Output> {
    public enum Compress {
        GZIP,
        ZSTD
    }

    @Schema(title = "VM id", description = "Id of the VM to clone.")
    @NotNull
    @PluginProperty(group = "main")
    private Property<String> vmId;

    @Schema(title = "Name", description = "Name label of the clone. Defaults to the source VM name chosen by XO.")
    @PluginProperty(group = "main")
    private Property<String> nameLabel;

    @Schema(title = "Fast clone", description = "Use a fast copy-on-write clone. Only used when `srId` is not set. Defaults to `true`.")
    @Builder.Default
    @PluginProperty(group = "advanced")
    private Property<Boolean> fast = Property.ofValue(true);

    @Schema(title = "Storage repository id", description = "Storage repository that receives a full copy of the disks. Setting it selects a full copy instead of a fast clone.")
    @PluginProperty(group = "advanced")
    private Property<String> srId;

    @Schema(title = "Compression", description = "Compression of a full copy: `GZIP` or `ZSTD`. Only used together with `srId`.")
    @PluginProperty(group = "advanced")
    private Property<Compress> compress;

    @Override
    public Output run(RunContext runContext) throws Exception {
        var rVmId = runContext.render(vmId).as(String.class).orElseThrow(() -> new IllegalArgumentException("'vmId' is required"));
        var rName = runContext.render(nameLabel).as(String.class).orElse(null);
        var rSrId = runContext.render(srId).as(String.class).orElse(null);

        var request = new CloneVmRequest();
        if (rSrId != null) {
            var full = new CloneVmRequestAnyOf1().srId(rSrId).nameLabel(rName);
            runContext.render(compress).as(Compress.class)
                .ifPresent(c -> full.compress(CloneVmRequestAnyOf1.CompressEnum.fromValue(c.name().toLowerCase())));
            request.setActualInstance(full);
        } else {
            request.setActualInstance(new CloneVmRequestAnyOf().nameLabel(rName).fast(runContext.render(fast).as(Boolean.class).orElse(true)));
        }

        try (var client = connect(runContext)) {
            var taskId = XoActions.postForTaskId(client, "clone VM " + rVmId, "/vms/" + ApiClient.urlEncode(rVmId) + "/actions/clone", request);
            var result = await(runContext, client, taskId);

            return Output.builder().taskId(result.taskId()).status(result.status()).vmId(result.resultId()).build();
        }
    }

    @SuperBuilder
    @Getter
    public static class Output extends XoTaskOutput {
        @Schema(title = "Clone VM id", description = "Id of the cloned VM. Empty when `waitForCompletion` is `false`.")
        private final String vmId;
    }
}
