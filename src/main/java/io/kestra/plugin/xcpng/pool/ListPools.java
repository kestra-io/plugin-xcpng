package io.kestra.plugin.xcpng.pool;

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
    title = "List pools",
    description = """
        Lists the XCP-ng pools known to Xen Orchestra, optionally narrowed with an XO `filter`. Without `fields`, `id`, `name_label`, `name_description`, `master` (the id of the pool master host) \
        and `HA_enabled` are returned.

        Required XO permission: read access to the pools."""
)
@Plugin(
    examples = {
        @Example(
            title = "List the pools and their master host",
            full = true,
            code = """
                id: xcpng_list_pools
                namespace: company.team

                tasks:
                  - id: list
                    type: io.kestra.plugin.xcpng.pool.ListPools
                    url: https://xo.example.org
                    token: "{{ secret('XO_TOKEN') }}"
                    fields:
                      - id
                      - name_label
                      - master
                      - HA_enabled
                """
        )
    }
)
public class ListPools extends AbstractXoList {
    @Override
    protected String collectionPath() {
        return "/pools";
    }

    @Override
    protected String defaultFields() {
        return "id,name_label,name_description,master,HA_enabled";
    }

    // raw JSON: a pool object is large and the typed SDK model would drop the fields it does not define
    @Override
    protected Object fetch(RunContext runContext, XoClient client, String fields, String filter, Double limit) throws Exception {
        return XoActions.getCollection(client, "/pools", fields, filter, limit);
    }
}
