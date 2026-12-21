package io.kestra.plugin.xcpng.vm;

import io.kestra.core.models.annotations.Example;
import io.kestra.core.models.annotations.Plugin;
import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.RunnableTask;
import io.kestra.core.runners.RunContext;
import io.kestra.plugin.xcpng.AbstractXoAsyncTask;
import io.kestra.plugin.xcpng.XoActions;
import io.kestra.plugin.xcpng.XoClient;
import io.kestra.plugin.xcpng.XoErrors;
import io.kestra.plugin.xcpng.XoLists;
import io.kestra.plugin.xcpng.XoStrictConversion;
import io.kestra.plugin.xcpng.XoTaskOutput;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.ToString;
import lombok.experimental.SuperBuilder;
import tech.vates.xenorchestra.client.ApiClient;
import tech.vates.xenorchestra.client.model.UnbrandCreateVmBody;
import tech.vates.xenorchestra.client.model.UnbrandCreateVmBodyInstall;
import tech.vates.xenorchestra.client.model.UnbrandCreateVmBodyVdisInner;
import tech.vates.xenorchestra.client.model.UnbrandCreateVmBodyVifsInner;

import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

@SuperBuilder
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
@Schema(
    title = "Create a VM from a template",
    description = """
        Creates a VM in a pool from a template (`create_vm`). The disks, network interfaces and install settings use the field names of the Xen Orchestra \
        `create_vm` API (`vdis`, `vifs`, `install`). With `waitForCompletion`, the task returns the new `vmId` once the VM exists; set `boot: true` to also start it.

        Required XO permission: create VMs in the target pool, and read the template."""
)
@Plugin(
    examples = {
        @Example(
            title = "Provision a VM from a template, wait for its IP address and register it in DNS",
            full = true,
            code = """
                id: provision_vm
                namespace: infra.xcpng

                inputs:
                  - id: hostname
                    type: STRING

                tasks:
                  - id: approval
                    type: io.kestra.plugin.core.flow.Pause

                  - id: create
                    type: io.kestra.plugin.xcpng.vm.CreateVm
                    url: https://xo.example.org
                    token: "{{ secret('XO_TOKEN') }}"
                    poolId: "{{ kv('XO_POOL_ID') }}"
                    template: "{{ kv('XO_TEMPLATE_DEBIAN12') }}"
                    nameLabel: "{{ inputs.hostname }}"
                    cloudConfig: "{{ read('cloud-init.yaml') }}"
                    boot: true

                  - id: get
                    type: io.kestra.plugin.xcpng.vm.GetVm
                    url: https://xo.example.org
                    token: "{{ secret('XO_TOKEN') }}"
                    vmId: "{{ outputs.create.vmId }}"
                    waitForIp: PT5M

                  - id: dns
                    type: io.kestra.plugin.core.http.Request
                    uri: https://infoblox.example.org/wapi/v2.12/record:a
                    method: POST
                    body: '{"name": "{{ inputs.hostname }}.example.org", "ipv4addr": "{{ outputs.get.addresses[''0/ipv4/0''] }}"}'
                """
        )
    }
)
public class CreateVm extends AbstractXoAsyncTask implements RunnableTask<CreateVm.Output> {
    private static final Pattern UUID = Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

    @Schema(title = "Pool id", description = "Id of the pool where the VM is created.")
    @NotNull
    @PluginProperty(group = "main")
    private Property<String> poolId;

    @Schema(title = "Template", description = "The `uuid` of the VM template to create the VM from, as returned by `ListTemplates`. An `id` of the form `<poolId>-<uuid>` (built-in templates) is accepted too: it is resolved to its `uuid` first.")
    @NotNull
    @PluginProperty(group = "main")
    private Property<String> template;

    @Schema(title = "Name", description = "Name label of the new VM.")
    @PluginProperty(group = "main")
    private Property<String> nameLabel;

    @Schema(title = "Description", description = "Name description of the new VM.")
    @PluginProperty(group = "main")
    private Property<String> nameDescription;

    @Schema(title = "vCPUs", description = "Number of vCPUs. Defaults to the template value.")
    @PluginProperty(group = "processing")
    private Property<Integer> cpus;

    @Schema(title = "Memory", description = "Memory in bytes. Defaults to the template value.")
    @PluginProperty(group = "processing")
    private Property<Long> memory;

    @Schema(
        title = "Disks",
        description = "Disks to create or override, using the `vdis` fields of the XO `create_vm` API, for example `{userdevice: \"0\", size: 21474836480, sr: <srId>}`."
    )
    @PluginProperty(group = "processing")
    private Property<List<Map<String, Object>>> vdis;

    @Schema(
        title = "Network interfaces",
        description = "Network interfaces, using the `vifs` fields of the XO `create_vm` API, for example `{network: <networkId>}`."
    )
    @PluginProperty(group = "processing")
    private Property<List<Map<String, Object>>> vifs;

    @Schema(title = "Affinity host", description = "Id of the host the VM should preferably run on.")
    @PluginProperty(group = "advanced")
    private Property<String> affinity;

    @Schema(
        title = "Install settings",
        description = "Installation source, using the `install` fields of the XO `create_vm` API, for example `{method: cdrom, repository: <vdiId>}`."
    )
    @PluginProperty(group = "advanced")
    private Property<Map<String, Object>> install;

    @Schema(title = "Cloud-init user data", description = "Cloud-init user configuration, for templates that support it.")
    @PluginProperty(group = "advanced")
    private Property<String> cloudConfig;

    @Schema(title = "Cloud-init network configuration", description = "Cloud-init network configuration, for templates that support it.")
    @PluginProperty(group = "advanced")
    private Property<String> networkConfig;

    @Schema(title = "Boot", description = "Start the VM right after creation. Defaults to the XO default (`false`).")
    @PluginProperty(group = "advanced")
    private Property<Boolean> boot;

    @Schema(title = "Create vTPM", description = "Attach a virtual TPM to the new VM.")
    @PluginProperty(group = "advanced")
    private Property<Boolean> createVtpm;

    @Override
    public Output run(RunContext runContext) throws Exception {
        var rPoolId = runContext.render(poolId).as(String.class).orElseThrow(() -> new IllegalArgumentException("'poolId' is required"));

        var rTemplate = runContext.render(template).as(String.class).orElseThrow(() -> new IllegalArgumentException("'template' is required"));

        var body = new UnbrandCreateVmBody()
            .nameLabel(runContext.render(nameLabel).as(String.class).orElse(null))
            .nameDescription(runContext.render(nameDescription).as(String.class).orElse(null))
            .cpus(runContext.render(cpus).as(Integer.class).map(Integer::doubleValue).orElse(null))
            .memory(runContext.render(memory).as(Long.class).map(Long::doubleValue).orElse(null))
            .affinity(runContext.render(affinity).as(String.class).orElse(null))
            .cloudConfig(runContext.render(cloudConfig).as(String.class).orElse(null))
            .networkConfig(runContext.render(networkConfig).as(String.class).orElse(null))
            .boot(runContext.render(boot).as(Boolean.class).orElse(null))
            .createVtpm(runContext.render(createVtpm).as(Boolean.class).orElse(null));

        try (var client = connect(runContext)) {
            body.template(templateUuid(client, rTemplate));
            var mapper = client.apiClient().getObjectMapper();
            var rVdis = XoLists.render(runContext, vdis, Map.class, "vdis");
            if (!rVdis.isEmpty()) {
                body.vdis(rVdis.stream()
                    .map(vdi -> XoStrictConversion.convertAnyOf(mapper, vdi, UnbrandCreateVmBodyVdisInner.class, UnbrandCreateVmBodyVdisInner.schemas.values(), "vdis", "field names of the XO create_vm `vdis` entries (snake_case)"))
                    .toList());
            }
            var rVifs = XoLists.render(runContext, vifs, Map.class, "vifs");
            if (!rVifs.isEmpty()) {
                body.vifs(rVifs.stream()
                    .map(vif -> XoStrictConversion.convertAnyOf(mapper, vif, UnbrandCreateVmBodyVifsInner.class, UnbrandCreateVmBodyVifsInner.schemas.values(), "vifs", "field names of the XO create_vm `vifs` entries (snake_case)"))
                    .toList());
            }
            var rInstall = runContext.render(install).asMap(String.class, Object.class);
            if (!rInstall.isEmpty()) {
                body.install(XoStrictConversion.convertAnyOf(mapper, rInstall, UnbrandCreateVmBodyInstall.class, UnbrandCreateVmBodyInstall.schemas.values(), "install", "field names of the XO create_vm `install` object"));
            }

            var taskId = XoActions.postForTaskId(client, "create VM in pool " + rPoolId, "/pools/" + ApiClient.urlEncode(rPoolId) + "/actions/create_vm", body);
            var result = await(runContext, client, taskId);
            var vmId = result.resultId();
            runContext.logger().info("Xen Orchestra task {} is {}, VM id: {}", result.taskId(), result.status(), vmId);

            return Output.builder().taskId(result.taskId()).status(result.status()).vmId(vmId).build();
        }
    }

    // create_vm only accepts the bare template uuid, while `ListTemplates` also returns `<poolId>-<uuid>` ids for built-in templates
    private static String templateUuid(XoClient client, String rTemplate) {
        if (UUID.matcher(rTemplate).matches()) {
            return rTemplate;
        }
        var resolved = XoErrors.call("resolve template " + rTemplate, () -> XoActions.getObject(client, "/vm-templates/" + ApiClient.urlEncode(rTemplate) + "?fields=uuid"));
        if (!(resolved.get("uuid") instanceof String uuid) || uuid.isBlank()) {
            throw new IllegalArgumentException("Template '" + rTemplate + "' has no uuid in Xen Orchestra: pass the `uuid` of the template as listed by ListTemplates.");
        }
        return uuid;
    }

    @SuperBuilder
    @Getter
    public static class Output extends XoTaskOutput {
        @Schema(title = "VM id", description = "Id of the created VM. Empty when `waitForCompletion` is `false`.")
        private final String vmId;
    }
}
