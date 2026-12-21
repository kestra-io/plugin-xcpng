package io.kestra.plugin.xcpng.vm;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.type.TypeReference;
import io.kestra.core.models.annotations.Example;
import io.kestra.core.models.annotations.Plugin;
import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.RunnableTask;
import io.kestra.core.runners.RunContext;
import io.kestra.plugin.xcpng.AbstractXoTask;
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

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

@SuperBuilder
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
@Schema(
    title = "Get a VM",
    description = """
        Returns the main attributes of a VM. With `waitForIp`, the task polls until the guest agent reports at least one IP address, which is what you need \
        before configuring DNS or running a script on a freshly created VM.

        Required XO permission: read access to the VM."""
)
@Plugin(
    examples = {
        @Example(
            title = "Wait up to five minutes for the IP address of a VM",
            full = true,
            code = """
                id: xcpng_get_vm
                namespace: company.team

                tasks:
                  - id: get
                    type: io.kestra.plugin.xcpng.vm.GetVm
                    url: https://xo.example.org
                    token: "{{ secret('XO_TOKEN') }}"
                    vmId: 4ae9f9a5-1f2e-4f0b-9d2a-0f4f6c1d7a10
                    waitForIp: PT5M

                  - id: log
                    type: io.kestra.plugin.core.log.Log
                    message: "{{ outputs.get.addresses }}"
                """
        )
    }
)
public class GetVm extends AbstractXoTask implements RunnableTask<GetVm.Output> {
    private static final TypeReference<LinkedHashMap<String, Object>> MAP = new TypeReference<>() {
    };
    private static final Set<String> KEPT_FIELDS = Set.of(
        "id", "uuid", "name_label", "name_description", "power_state", "addresses", "mainIpAddress", "tags", "CPUs", "memory",
        "os_version", "startTime", "installTime", "managementAgentDetected", "high_availability", "auto_poweron", "notes"
    );
    private static final Duration IP_POLL_INTERVAL = Duration.ofSeconds(5);

    @Schema(title = "VM id", description = "Id (UUID) of the virtual machine.")
    @NotNull
    @PluginProperty(group = "main")
    private Property<String> vmId;

    @Schema(
        title = "Wait for an IP address",
        description = "Maximum time to wait until the VM reports at least one address. Leave empty to return immediately. The guest tools must be installed in the VM."
    )
    @PluginProperty(group = "execution")
    private Property<Duration> waitForIp;

    @Override
    public Output run(RunContext runContext) throws Exception {
        var rVmId = runContext.render(vmId).as(String.class).orElseThrow(() -> new IllegalArgumentException("'vmId' is required"));
        var rWaitForIp = runContext.render(waitForIp).as(Duration.class).orElse(null);

        try (var client = connect(runContext)) {
            var mapper = client.apiClient().getObjectMapper().copy().setSerializationInclusion(JsonInclude.Include.NON_NULL);
            var deadline = rWaitForIp == null ? 0L : System.nanoTime() + rWaitForIp.toNanos();

            Map<String, Object> vm;
            Map<String, Object> addresses;
            while (true) {
                var model = XoErrors.call("get VM " + rVmId, () -> client.vms().getVm(rVmId));
                vm = mapper.convertValue(model, MAP);
                vm.replaceAll((key, value) -> XoItems.integral(value));
                addresses = vm.get("addresses") instanceof Map<?, ?> found ? mapper.convertValue(found, MAP) : Map.of();

                if (rWaitForIp == null || !addresses.isEmpty()) {
                    break;
                }
                if (System.nanoTime() >= deadline) {
                    throw new IllegalStateException(
                        "VM " + rVmId + " reported no IP address within " + rWaitForIp
                            + ". Check that the guest tools (xe-guest-utilities) are installed and running in the VM, and that it has a network."
                    );
                }
                runContext.logger().debug("VM {} has no IP address yet", rVmId);
                Thread.sleep(IP_POLL_INTERVAL.toMillis());
            }

            var trimmed = new LinkedHashMap<String, Object>();
            vm.forEach((key, value) -> {
                if (KEPT_FIELDS.contains(key)) {
                    trimmed.put(key, value);
                }
            });

            return Output.builder()
                .vm(trimmed)
                .addresses(addresses)
                .powerState((String) vm.get("power_state"))
                .build();
        }
    }

    @Builder
    @Getter
    public static class Output implements io.kestra.core.models.tasks.Output {
        @Schema(title = "VM", description = "Main attributes of the VM, with the XO field names (`name_label`, `power_state`, `addresses`, ...).")
        private final Map<String, Object> vm;

        @Schema(title = "Addresses", description = "Addresses reported by the guest agent, keyed like XO does, for example `0/ipv4/0`. Empty when the guest reports none.")
        private final Map<String, Object> addresses;

        @Schema(title = "Power state", description = "Power state of the VM, for example `Running` or `Halted`.")
        private final String powerState;
    }
}
