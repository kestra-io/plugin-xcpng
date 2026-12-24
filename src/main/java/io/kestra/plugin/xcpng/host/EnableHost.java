package io.kestra.plugin.xcpng.host;

import io.kestra.core.models.annotations.Example;
import io.kestra.core.models.annotations.Plugin;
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
    title = "Enable a host",
    description = """
        Enables a host, which takes it out of maintenance mode: a disabled host runs its VMs but accepts no new one, and an enabled host accepts VMs again, started or migrated onto it. \
        Run it after `DisableHost` once the maintenance is over. VMs that were evacuated are not moved back.

        Required XO permission: the `enable` action on the host. See the plugin documentation for the async model (`waitForCompletion`, `waitTimeout`)."""
)
@Plugin(
    examples = {
        @Example(
            title = "Bring a host back after maintenance",
            full = true,
            code = """
                id: xcpng_enable_host
                namespace: company.team

                tasks:
                  - id: enable
                    type: io.kestra.plugin.xcpng.host.EnableHost
                    url: https://xo.example.org
                    token: "{{ secret('XO_TOKEN') }}"
                    hostId: 3d6764fe-dc88-42bf-9147-c87d54a73f21
                """
        )
    }
)
public class EnableHost extends AbstractHostAction {
    @Override
    protected String action() {
        return "enable";
    }

    @Override
    protected boolean enabledAfter() {
        return true;
    }
}
