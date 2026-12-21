package io.kestra.plugin.xcpng.pool;

import io.kestra.core.models.annotations.Example;
import io.kestra.core.models.annotations.Plugin;
import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.Output;
import io.kestra.core.models.tasks.RunnableTask;
import io.kestra.core.runners.RunContext;
import io.kestra.plugin.xcpng.AbstractXoTask;
import io.kestra.plugin.xcpng.XoActions;
import io.kestra.plugin.xcpng.XoErrors;
import io.kestra.plugin.xcpng.XoItems;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import lombok.Builder;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.ToString;
import lombok.experimental.SuperBuilder;
import tech.vates.xenorchestra.client.ApiClient;

import java.util.List;
import java.util.Map;

@SuperBuilder
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
@Schema(
    title = "Get the missing patches of a pool",
    description = """
        Lists the patches (updates) that the hosts of a pool have not installed yet, as Xen Orchestra reports them. The entries follow XO: an XCP-ng pool lists RPM updates (`name`, `version`, `release`, `description`, `size`), \
        a XenServer pool lists hotfixes. An empty list means the pool is up to date. The list can be long on a pool that is far behind: use `size` for a simple check.

        Required XO permission: read access to the pool."""
)
@Plugin(
    examples = {
        @Example(
            title = "Alert when a pool has missing patches",
            full = true,
            code = """
                id: xcpng_missing_patches
                namespace: company.team

                tasks:
                  - id: patches
                    type: io.kestra.plugin.xcpng.pool.GetMissingPatches
                    url: https://xo.example.org
                    token: "{{ secret('XO_TOKEN') }}"
                    poolId: 6e0c5f16-923f-2971-a07d-ad1486f67309

                  - id: report
                    type: io.kestra.plugin.core.log.Log
                    level: WARN
                    runIf: "{{ outputs.patches.size > 0 }}"
                    message: "{{ outputs.patches.size }} patch(es) missing on the pool"
                """
        )
    }
)
public class GetMissingPatches extends AbstractXoTask implements RunnableTask<GetMissingPatches.PatchesOutput> {
    @Schema(title = "Pool id", description = "Id (UUID) of the pool.")
    @NotNull
    @PluginProperty(group = "main")
    private Property<String> poolId;

    @Override
    public PatchesOutput run(RunContext runContext) throws Exception {
        var rPoolId = runContext.render(poolId).as(String.class).orElseThrow(() -> new IllegalArgumentException("'poolId' is required"));

        try (var client = connect(runContext)) {
            // raw JSON: the SDK model is a union of the XCP-ng and XenServer shapes that matches neither reliably
            var raw = XoErrors.call("get the missing patches of pool " + rPoolId, () -> XoActions.getList(client, "/pools/" + ApiClient.urlEncode(rPoolId) + "/missing_patches"));
            var patches = XoItems.toItems(raw, client.apiClient().getObjectMapper());
            runContext.logger().info("Pool {} has {} missing patch(es)", rPoolId, patches.size());
            return PatchesOutput.builder().patches(patches).size(patches.size()).build();
        }
    }

    @Builder
    @Getter
    public static class PatchesOutput implements Output {
        @Schema(title = "Missing patches", description = "The patches as Xen Orchestra reports them. Empty when the pool is up to date.")
        private final List<Map<String, Object>> patches;

        @Schema(title = "Number of missing patches", description = "Number of entries in `patches`.")
        private final Integer size;
    }
}
