package io.kestra.plugin.xcpng.vm;

import io.kestra.core.models.annotations.Example;
import io.kestra.core.models.annotations.Plugin;
import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.property.Property;
import io.kestra.core.runners.RunContext;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.ToString;
import lombok.experimental.SuperBuilder;
import tech.vates.xenorchestra.client.model.StartVmRequest;

@SuperBuilder
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
@Schema(
    title = "Start a VM",
    description = """
        Powers on a halted VM. Optionally pins the start to a given host of the pool.

        Required XO permission: operate on the VM. See the plugin documentation for the async model (`waitForCompletion`, `waitTimeout`)."""
)
@Plugin(
    examples = {
        @Example(
            title = "Start a VM",
            full = true,
            code = """
                id: xcpng_start_vm
                namespace: company.team

                tasks:
                  - id: startVm
                    type: io.kestra.plugin.xcpng.vm.StartVm
                    url: https://xo.example.org
                    token: "{{ secret('XO_TOKEN') }}"
                    vmId: 4ae9f9a5-1f2e-4f0b-9d2a-0f4f6c1d7a10
                """
        )
    }
)
public class StartVm extends AbstractVmAction {
    @Schema(title = "Host id", description = "Id of the host to start the VM on. Leave empty to let XO choose.")
    @PluginProperty(group = "advanced")
    private Property<String> hostId;

    @Override
    protected VmCall prepare(RunContext runContext) throws Exception {
        var rHostId = runContext.render(hostId).as(String.class).orElse(null);
        var request = new StartVmRequest().hostId(rHostId);
        return (api, id) -> api.startVm(id, null, request);
    }
}
