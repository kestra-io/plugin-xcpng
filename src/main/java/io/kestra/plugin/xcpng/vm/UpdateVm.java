package io.kestra.plugin.xcpng.vm;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.exc.UnrecognizedPropertyException;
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
import tech.vates.xenorchestra.client.model.UpdateVmRequestBody;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@SuperBuilder
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
@Schema(
    title = "Update a VM",
    description = """
        Updates VM fields (`PATCH /vms/{id}`) and adds or removes tags. The update is synchronous: when the task ends, XO has applied it. \
        Properties not set are left unchanged.

        Required XO permission: administer the VM."""
)
@Plugin(
    examples = {
        @Example(
            title = "Rename a VM and tag it",
            full = true,
            code = """
                id: xcpng_update_vm
                namespace: company.team

                tasks:
                  - id: update
                    type: io.kestra.plugin.xcpng.vm.UpdateVm
                    url: https://xo.example.org
                    token: "{{ secret('XO_TOKEN') }}"
                    vmId: 4ae9f9a5-1f2e-4f0b-9d2a-0f4f6c1d7a10
                    nameLabel: web-01
                    addTags:
                      - managed-by-kestra
                """
        )
    }
)
public class UpdateVm extends AbstractXoTask implements RunnableTask<VoidOutput> {
    @Schema(title = "VM id", description = "Id (UUID) of the virtual machine.")
    @NotNull
    @PluginProperty(group = "main")
    private Property<String> vmId;

    @Schema(title = "Name", description = "New name label.")
    @PluginProperty(group = "main")
    private Property<String> nameLabel;

    @Schema(title = "Description", description = "New name description.")
    @PluginProperty(group = "main")
    private Property<String> nameDescription;

    @Schema(title = "Notes", description = "New notes.")
    @PluginProperty(group = "main")
    private Property<String> notes;

    @Schema(title = "vCPUs", description = "New number of vCPUs.")
    @PluginProperty(group = "processing")
    private Property<Integer> cpus;

    @Schema(title = "Start with the host", description = "Whether the VM starts automatically with its host.")
    @PluginProperty(group = "processing")
    private Property<Boolean> autoPoweron;

    @Schema(
        title = "Other fields",
        description = "Any other field of the XO `PATCH /vms/{id}` body, with its camelCase name, for example `{highAvailability: best-effort, secureBoot: true}`. The dedicated properties override the same key."
    )
    @PluginProperty(group = "advanced")
    private Property<Map<String, Object>> properties;

    @Schema(title = "Tags to add", description = "Tags to add to the VM.")
    @PluginProperty(group = "processing")
    private Property<List<String>> addTags;

    @Schema(title = "Tags to remove", description = "Tags to remove from the VM.")
    @PluginProperty(group = "processing")
    private Property<List<String>> removeTags;

    @Override
    public VoidOutput run(RunContext runContext) throws Exception {
        var rVmId = runContext.render(vmId).as(String.class).orElseThrow(() -> new IllegalArgumentException("'vmId' is required"));
        var rProperties = runContext.render(properties).asMap(String.class, Object.class);

        var client = connect(runContext);
        var mapper = client.apiClient().getObjectMapper();

        UpdateVmRequestBody body;
        try {
            body = rProperties.isEmpty()
                ? new UpdateVmRequestBody()
                : mapper.copy().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).convertValue(rProperties, UpdateVmRequestBody.class);
        } catch (IllegalArgumentException e) {
            if (e.getCause() instanceof UnrecognizedPropertyException unknown) {
                throw new IllegalArgumentException(
                    "Unknown key '" + unknown.getPropertyName() + "' in 'properties'. Use the camelCase field names of the XO PATCH /vms/{id} body, one of: "
                        + unknown.getKnownPropertyIds().stream().map(Object::toString).sorted().collect(Collectors.joining(", ")), e
                );
            }
            throw new IllegalArgumentException("Invalid 'properties' value: " + e.getMessage(), e);
        }
        runContext.render(nameLabel).as(String.class).ifPresent(body::setNameLabel);
        runContext.render(nameDescription).as(String.class).ifPresent(body::setNameDescription);
        runContext.render(notes).as(String.class).ifPresent(body::setNotes);
        runContext.render(cpus).as(Integer.class).ifPresent(value -> body.setCpus(value.doubleValue()));
        runContext.render(autoPoweron).as(Boolean.class).ifPresent(body::setAutoPoweron);

        if (!mapper.convertValue(body, Map.class).isEmpty()) {
            XoErrors.run("update VM " + rVmId, () -> client.vms().updateVm(rVmId, body));
        }
        for (var tag : runContext.render(addTags).asList(String.class)) {
            XoErrors.run("add tag to VM " + rVmId, () -> client.vms().putVmTag(rVmId, tag));
        }
        for (var tag : runContext.render(removeTags).asList(String.class)) {
            XoErrors.run("remove tag from VM " + rVmId, () -> client.vms().deleteVmTag(rVmId, tag));
        }
        runContext.logger().info("Updated VM {}", rVmId);
        return null;
    }
}
