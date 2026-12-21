package io.kestra.plugin.xcpng.vm;

import io.kestra.core.models.annotations.Example;
import io.kestra.core.models.annotations.Plugin;
import io.kestra.core.runners.RunContext;
import io.kestra.plugin.xcpng.AbstractXoList;
import io.kestra.plugin.xcpng.XoClient;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.ToString;
import lombok.experimental.SuperBuilder;
import tech.vates.xenorchestra.client.ApiException;

@SuperBuilder
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
@Schema(
    title = "List VMs",
    description = """
        Lists the VMs known to Xen Orchestra, optionally narrowed with an XO `filter`. Without `fields`, `id`, `name_label`, `name_description`, `power_state` \
        and `tags` are returned. On large estates, set `limit` or use `fetchType: STORE`.

        Required XO permission: read access to the VMs."""
)
@Plugin(
    examples = {
        @Example(
            title = "List the running VMs",
            full = true,
            code = """
                id: xcpng_list_vms
                namespace: company.team

                tasks:
                  - id: list
                    type: io.kestra.plugin.xcpng.vm.ListVms
                    url: https://xo.example.org
                    token: "{{ secret('XO_TOKEN') }}"
                    filter: "power_state:Running"
                    fields:
                      - id
                      - name_label
                      - power_state
                      - addresses
                """
        )
    }
)
public class ListVms extends AbstractXoList {
    @Override
    protected String collectionPath() {
        return "/vms";
    }

    @Override
    protected String defaultFields() {
        return "id,name_label,name_description,power_state,tags";
    }

    @Override
    protected Object fetch(RunContext runContext, XoClient client, String fields, String filter, Double limit) throws ApiException {
        var response = client.vms().getVms(fields, false, false, filter, limit);
        return response == null ? null : response.getActualInstance();
    }
}
