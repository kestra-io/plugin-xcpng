package io.kestra.plugin.xcpng.template;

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
    title = "List VM templates",
    description = """
        Lists the VM templates. Without `fields`, `id`, `uuid`, `name_label`, `name_description` and `isDefaultTemplate` are returned. Pass the `uuid` to `CreateVm` as `template`: the `id` of a built-in template is `<poolId>-<uuid>` and `CreateVm` resolves it to the `uuid`.

        Required XO permission: read access to the templates."""
)
@Plugin(
    examples = {
        @Example(
            title = "Find a template by name",
            full = true,
            code = """
                id: xcpng_list_templates
                namespace: company.team

                tasks:
                  - id: list
                    type: io.kestra.plugin.xcpng.template.ListTemplates
                    url: https://xo.example.org
                    token: "{{ secret('XO_TOKEN') }}"
                    filter: "name_label:/Debian/"
                """
        )
    }
)
public class ListTemplates extends AbstractXoList {
    @Override
    protected String collectionPath() {
        return "/vm-templates";
    }

    @Override
    protected String defaultFields() {
        return "id,uuid,name_label,name_description,isDefaultTemplate";
    }

    @Override
    protected Object fetch(RunContext runContext, XoClient client, String fields, String filter, Double limit) throws ApiException {
        var response = client.vms().getVmTemplates(fields, false, false, filter, limit);
        return response == null ? null : response.getActualInstance();
    }
}
