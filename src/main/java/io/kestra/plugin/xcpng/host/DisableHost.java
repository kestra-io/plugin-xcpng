package io.kestra.plugin.xcpng.host;

import io.kestra.core.models.annotations.Example;
import io.kestra.core.models.annotations.Plugin;
import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.property.Property;
import io.kestra.core.runners.RunContext;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Builder;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.ToString;
import lombok.experimental.SuperBuilder;

import java.util.LinkedHashMap;

@SuperBuilder
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
@Schema(
    title = "Disable a host",
    description = """
        Disables a host, which puts it in maintenance mode: it keeps running its VMs but no new VM can start or be migrated onto it. With `evacuate: true`, XO also live-migrates the VMs running on the host \
        to the other hosts of the pool, so that the host can be rebooted or powered off: this needs enough free memory on the other hosts and a storage the VMs can migrate with. \
        Without `evacuate`, the VMs stay where they are and are interrupted by a reboot. If the evacuation fails, XO enables the host again and the task fails. \
        With `force: true` the host is disabled even if its VMs could not be evacuated, and the task still succeeds without telling whether they moved: check where they run before rebooting it. Re-enable the host with `EnableHost` when the maintenance is over.

        Required XO permission: the `disable` action on the host, and `evacuate` with `evacuate: true`. See the plugin documentation for the async model (`waitForCompletion`, `waitTimeout`)."""
)
@Plugin(
    examples = {
        @Example(
            title = "Put a host in maintenance mode",
            full = true,
            code = """
                id: xcpng_host_maintenance
                namespace: company.team

                tasks:
                  - id: disable
                    type: io.kestra.plugin.xcpng.host.DisableHost
                    url: https://xo.example.org
                    token: "{{ secret('XO_TOKEN') }}"
                    hostId: 3d6764fe-dc88-42bf-9147-c87d54a73f21
                    evacuate: true
                """
        )
    }
)
public class DisableHost extends AbstractHostAction {
    @Schema(
        title = "Evacuate the host",
        description = """
            When `true`, the VMs running on the host are live-migrated to the other hosts of the pool. Defaults to `false`: the host is only disabled."""
    )
    @Builder.Default
    @PluginProperty(group = "advanced")
    private Property<Boolean> evacuate = Property.ofValue(false);

    @Schema(
        title = "Ignore evacuation errors",
        description = """
            With `evacuate: true`, keep the host disabled when its VMs cannot be migrated instead of failing. Those VMs stay running on the host, and the task succeeds without telling \
            whether any VM moved: check with `ListVms` (`$container`) before rebooting the host. Defaults to `false`. Not allowed without `evacuate`."""
    )
    @Builder.Default
    @PluginProperty(group = "advanced")
    private Property<Boolean> force = Property.ofValue(false);

    @Override
    protected String action() {
        return "disable";
    }

    @Override
    protected boolean enabledAfter() {
        return false;
    }

    @Override
    protected Object body(RunContext runContext) throws Exception {
        var rEvacuate = runContext.render(evacuate).as(Boolean.class).orElse(false);
        var rForce = runContext.render(force).as(Boolean.class).orElse(false);
        if (rForce && !rEvacuate) {
            throw new IllegalArgumentException("'force' only applies to an evacuation: set 'evacuate: true' as well, or remove 'force'");
        }
        if (!rEvacuate) {
            return null;
        }
        var body = new LinkedHashMap<String, Object>();
        body.put("evacuate", true);
        if (rForce) {
            body.put("force", true);
            runContext.logger().warn("'force: true': XO disables the host even if its VMs cannot be evacuated, and this task does not tell whether they moved");
        }
        return body;
    }
}
