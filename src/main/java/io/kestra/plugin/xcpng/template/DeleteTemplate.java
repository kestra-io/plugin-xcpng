package io.kestra.plugin.xcpng.template;

import io.kestra.core.models.annotations.Example;
import io.kestra.core.models.annotations.Plugin;
import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.RunnableTask;
import io.kestra.core.models.tasks.VoidOutput;
import io.kestra.core.runners.RunContext;
import io.kestra.plugin.xcpng.AbstractXoTask;
import io.kestra.plugin.xcpng.XoErrors;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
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
    title = "Delete a VM template",
    description = """
        Deletes a VM template and its disks (`DELETE /vm-templates/{id}`). The call is synchronous. XO refuses to delete its built-in default templates.

        Required XO permission: administer the template."""
)
@Plugin(
    examples = {
        @Example(
            title = "Delete a VM template",
            full = true,
            code = """
                id: xcpng_delete_template
                namespace: company.team

                tasks:
                  - id: delete
                    type: io.kestra.plugin.xcpng.template.DeleteTemplate
                    url: https://xo.example.org
                    token: "{{ secret('XO_TOKEN') }}"
                    templateId: 2b8d0e4f-6a1c-4f55-9a53-1d3c7e9f0a42
                """
        )
    }
)
public class DeleteTemplate extends AbstractXoTask implements RunnableTask<VoidOutput> {
    @Schema(title = "Template id", description = "Id of the VM template to delete.")
    @NotNull
    @PluginProperty(group = "main")
    private Property<String> templateId;

    @Override
    public VoidOutput run(RunContext runContext) throws Exception {
        var rTemplateId = runContext.render(templateId).as(String.class).orElseThrow(() -> new IllegalArgumentException("'templateId' is required"));

        try (var client = connect(runContext)) {
            XoErrors.run("delete template " + rTemplateId, () -> client.vms().deleteVmTemplate(rTemplateId));
            runContext.logger().info("Deleted template {}", rTemplateId);
            return null;
        }
    }
}
