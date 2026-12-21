package io.kestra.plugin.xcpng.vm;

import io.kestra.core.models.annotations.Example;
import io.kestra.core.models.annotations.Plugin;
import io.kestra.core.runners.RunContext;
import io.swagger.v3.oas.annotations.media.Schema;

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
    title = "Pause a VM",
    description = """
        Pauses a running VM in memory (Xen specific). Unlike suspend, the VM stays in RAM.

        Required XO permission: operate on the VM. See the plugin documentation for the async model (`waitForCompletion`, `waitTimeout`)."""
)
@Plugin(
    examples = {
        @Example(
            title = "Pause a VM",
            full = true,
            code = """
                id: xcpng_pause_vm
                namespace: company.team

                tasks:
                  - id: pauseVm
                    type: io.kestra.plugin.xcpng.vm.PauseVm
                    url: https://xo.example.org
                    token: "{{ secret('XO_TOKEN') }}"
                    vmId: 4ae9f9a5-1f2e-4f0b-9d2a-0f4f6c1d7a10
                """
        )
    }
)
public class PauseVm extends AbstractVmAction {

    @Override
    protected VmCall prepare(RunContext runContext) throws Exception {
        return (api, id) -> api.pauseVm(id, null);
    }
}
