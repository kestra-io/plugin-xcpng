package io.kestra.plugin.xcpng.vm;

import io.kestra.core.models.annotations.Example;
import io.kestra.core.models.annotations.Plugin;
import io.kestra.core.runners.RunContext;
import io.swagger.v3.oas.annotations.media.Schema;
import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.property.Property;
import lombok.Builder;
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
    title = "Reboot a VM",
    description = """
        Reboot a VM cleanly through the guest tools (`clean_reboot`), or hard (`hard_reboot`) when `force` is `true`. A clean operation needs the guest tools installed and may be ignored by the guest.

        Required XO permission: operate on the VM. See the plugin documentation for the async model (`waitForCompletion`, `waitTimeout`)."""
)
@Plugin(
    examples = {
        @Example(
            title = "Reboot a VM",
            full = true,
            code = """
                id: xcpng_reboot_vm
                namespace: company.team

                tasks:
                  - id: rebootVm
                    type: io.kestra.plugin.xcpng.vm.RebootVm
                    url: https://xo.example.org
                    token: "{{ secret('XO_TOKEN') }}"
                    vmId: 4ae9f9a5-1f2e-4f0b-9d2a-0f4f6c1d7a10
                """
        )
    }
)
public class RebootVm extends AbstractVmAction {
    @Schema(title = "Force", description = "When `true`, use the hard variant that does not involve the guest operating system. Defaults to `false` (clean).")
    @Builder.Default
    @PluginProperty(group = "advanced")
    private Property<Boolean> force = Property.ofValue(false);

    @Override
    protected VmCall prepare(RunContext runContext) throws Exception {
        var rForce = runContext.render(force).as(Boolean.class).orElse(false);
        return rForce ? (api, id) -> api.hardRebootVm(id, null) : (api, id) -> api.cleanRebootVm(id, null);
    }
}
