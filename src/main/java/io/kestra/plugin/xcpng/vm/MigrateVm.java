package io.kestra.plugin.xcpng.vm;

import io.kestra.core.models.annotations.Example;
import io.kestra.core.models.annotations.Plugin;
import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.property.Property;
import io.kestra.core.runners.RunContext;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.ToString;
import lombok.experimental.SuperBuilder;
import tech.vates.xenorchestra.client.model.MigrateVmRequest;
import tech.vates.xenorchestra.client.model.MigrateVmRequestAnyOf;
import tech.vates.xenorchestra.client.model.MigrateVmRequestAnyOf1;

import java.util.Map;

@SuperBuilder
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
@Schema(
    title = "Migrate a VM",
    description = """
        Live-migrates a VM to another host. The VM must be running with its guest tools up, otherwise XO answers `VM_LACKS_FEATURE`. Within a pool, only `hostId` is needed. Setting `srId`, `srIdByVdiId` or `networkIdByVifId` also moves the disks \
        and network interfaces, which allows a migration across pools.

        Required XO permission: operate on the VM and on the target host."""
)
@Plugin(
    examples = {
        @Example(
            title = "Migrate a VM to another host of the pool",
            full = true,
            code = """
                id: xcpng_migrate_vm
                namespace: company.team

                tasks:
                  - id: migrate
                    type: io.kestra.plugin.xcpng.vm.MigrateVm
                    url: https://xo.example.org
                    token: "{{ secret('XO_TOKEN') }}"
                    vmId: 4ae9f9a5-1f2e-4f0b-9d2a-0f4f6c1d7a10
                    hostId: 9c6e1a3e-52f1-4a42-8c61-6f3a0d1b2c77
                """
        )
    }
)
public class MigrateVm extends AbstractVmAction {
    @Schema(title = "Target host id", description = "Id of the host to migrate the VM to.")
    @NotNull
    @PluginProperty(group = "main")
    private Property<String> hostId;

    @Schema(title = "Migration network id", description = "Network used to transfer the VM data.")
    @PluginProperty(group = "advanced")
    private Property<String> migrationNetworkId;

    @Schema(title = "Bypass CPU check", description = "Skip the CPU compatibility check between the hosts.")
    @PluginProperty(group = "advanced")
    private Property<Boolean> bypassCpuCheck;

    @Schema(title = "Target storage repository id", description = "Storage repository that receives all the VM disks (cross-pool migration).")
    @PluginProperty(group = "advanced")
    private Property<String> srId;

    @Schema(title = "Storage repository per disk", description = "Map of VDI id to target storage repository id (cross-pool migration).")
    @PluginProperty(group = "advanced")
    private Property<Map<String, String>> srIdByVdiId;

    @Schema(title = "Network per interface", description = "Map of VIF id to target network id (cross-pool migration).")
    @PluginProperty(group = "advanced")
    private Property<Map<String, String>> networkIdByVifId;

    @Override
    protected VmCall prepare(RunContext runContext) throws Exception {
        var rHostId = runContext.render(hostId).as(String.class).orElseThrow(() -> new IllegalArgumentException("'hostId' is required"));
        var rNetwork = runContext.render(migrationNetworkId).as(String.class).orElse(null);
        var rBypass = runContext.render(bypassCpuCheck).as(Boolean.class).orElse(null);
        var rSrId = runContext.render(srId).as(String.class).orElse(null);
        var rSrByVdi = runContext.render(srIdByVdiId).asMap(String.class, String.class);
        var rNetworkByVif = runContext.render(networkIdByVifId).asMap(String.class, String.class);

        var request = new MigrateVmRequest();
        if (rSrId != null || !rSrByVdi.isEmpty() || !rNetworkByVif.isEmpty()) {
            var crossPool = new MigrateVmRequestAnyOf1().hostId(rHostId).migrationNetworkId(rNetwork).bypassCpuCheck(rBypass).srId(rSrId);
            if (!rSrByVdi.isEmpty()) {
                crossPool.srIdByVdiId(rSrByVdi);
            }
            if (!rNetworkByVif.isEmpty()) {
                crossPool.networkIdByVifId(rNetworkByVif);
            }
            request.setActualInstance(crossPool);
        } else {
            request.setActualInstance(new MigrateVmRequestAnyOf().hostId(rHostId).migrationNetworkId(rNetwork).bypassCpuCheck(rBypass));
        }

        return (api, id) -> api.migrateVm(id, request, null);
    }
}
