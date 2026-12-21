package io.kestra.plugin.xcpng.snapshot;

import io.kestra.core.models.annotations.Example;
import io.kestra.core.models.annotations.Plugin;
import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.property.Property;
import io.kestra.core.runners.RunContext;
import io.kestra.plugin.xcpng.AbstractXoList;
import io.kestra.plugin.xcpng.XoClient;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.ToString;
import lombok.experimental.SuperBuilder;
import org.apache.commons.lang3.StringUtils;
import tech.vates.xenorchestra.client.ApiException;

@SuperBuilder
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
@Schema(
    title = "List VM snapshots",
    description = """
        Lists VM snapshots, optionally only those of one VM. Without `fields`, `id`, `name_label`, `snapshot_time` and `tags` are returned.

        Required XO permission: read access to the snapshots."""
)
@Plugin(
    examples = {
        @Example(
            title = "List the snapshots of a VM",
            full = true,
            code = """
                id: xcpng_list_snapshots
                namespace: company.team

                tasks:
                  - id: list
                    type: io.kestra.plugin.xcpng.snapshot.ListVmSnapshots
                    url: https://xo.example.org
                    token: "{{ secret('XO_TOKEN') }}"
                    vmId: 4ae9f9a5-1f2e-4f0b-9d2a-0f4f6c1d7a10
                """
        )
    }
)
public class ListVmSnapshots extends AbstractXoList {
    @Schema(title = "VM id", description = "Only list the snapshots of this VM. It is added to `filter` as `$snapshot_of:<vmId>`.")
    @PluginProperty(group = "processing")
    private Property<String> vmId;

    @Override
    protected String collectionPath() {
        return "/vm-snapshots";
    }

    @Override
    protected String defaultFields() {
        return "id,name_label,snapshot_time,tags";
    }

    @Override
    protected String effectiveFilter(RunContext runContext, String renderedFilter) throws Exception {
        var rVmId = runContext.render(vmId).as(String.class).orElse(null);
        if (rVmId == null) {
            return renderedFilter;
        }
        var byVm = "$snapshot_of:" + rVmId;
        return StringUtils.isBlank(renderedFilter) ? byVm : byVm + " " + renderedFilter;
    }

    @Override
    protected Object fetch(RunContext runContext, XoClient client, String fields, String filter, Double limit) throws ApiException {
        var response = client.vms().getVmSnapshots(fields, false, false, filter, limit);
        return response == null ? null : response.getActualInstance();
    }
}
