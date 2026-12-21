package io.kestra.plugin.xcpng.host;

import io.kestra.core.models.annotations.Example;
import io.kestra.core.models.annotations.Plugin;
import io.kestra.core.runners.RunContext;
import io.kestra.plugin.xcpng.AbstractXoList;
import io.kestra.plugin.xcpng.XoActions;
import io.kestra.plugin.xcpng.XoClient;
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
    title = "List hosts",
    description = """
        Lists the XCP-ng hosts known to Xen Orchestra, optionally narrowed with an XO `filter`. Without `fields`, `id`, `name_label`, `name_description`, `power_state`, `enabled`, `address` \
        and `version` are returned. `enabled` is `false` for a host that was disabled, for example for maintenance.

        Required XO permission: read access to the hosts."""
)
@Plugin(
    examples = {
        @Example(
            title = "List the disabled hosts",
            full = true,
            code = """
                id: xcpng_disabled_hosts
                namespace: company.team

                tasks:
                  - id: list
                    type: io.kestra.plugin.xcpng.host.ListHosts
                    url: https://xo.example.org
                    token: "{{ secret('XO_TOKEN') }}"
                    filter: "enabled:false"
                    fields:
                      - id
                      - name_label
                      - enabled
                      - power_state
                """
        )
    }
)
public class ListHosts extends AbstractXoList {
    @Override
    protected String collectionPath() {
        return "/hosts";
    }

    @Override
    protected String defaultFields() {
        return "id,name_label,name_description,power_state,enabled,address,version";
    }

    // raw JSON: a host object is large and the typed SDK model would drop the fields it does not define
    @Override
    protected Object fetch(RunContext runContext, XoClient client, String fields, String filter, Double limit) throws Exception {
        return XoActions.getCollection(client, "/hosts", fields, filter, limit);
    }
}
