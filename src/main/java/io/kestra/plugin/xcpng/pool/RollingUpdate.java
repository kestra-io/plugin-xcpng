package io.kestra.plugin.xcpng.pool;

import io.kestra.core.models.annotations.Example;
import io.kestra.core.models.annotations.Plugin;
import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.RunnableTask;
import io.kestra.core.runners.RunContext;
import io.kestra.plugin.xcpng.AbstractXoAsyncTask;
import io.kestra.plugin.xcpng.XoActions;
import io.kestra.plugin.xcpng.XoTaskOutput;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.ToString;
import lombok.experimental.SuperBuilder;
import tech.vates.xenorchestra.client.ApiClient;

import java.time.Duration;

@SuperBuilder
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
@Schema(
    title = "Run a rolling pool update",
    description = """
        Installs the missing patches on every host of a pool, one host at a time, as the XO rolling pool update does.

        **This changes live infrastructure.** For each host in turn, XO disables it, migrates its running VMs to the other hosts, installs the updates, **reboots the host**, and enables it again. \
        VMs are live-migrated and the pool runs with one host fewer for the whole update. The other hosts need enough free memory to take the VMs, \
        and a VM that cannot be migrated, for example one pinned to a device of its host, blocks the update. Run it in a maintenance window, and check the pool first with `GetMissingPatches`.

        **Precondition:** every running VM must be able to leave its host, which takes at least 2 hosts with a shared storage, or halted VMs. Otherwise, for example on a single-host pool, \
        XO refuses the update with `CANNOT_EVACUATE_HOST` before patching or rebooting anything.

        XO answers with a task that lasts the whole update, so `waitTimeout` defaults to 6 hours: it covers about a dozen hosts at 20 to 30 minutes each, \
        where a small pool takes an hour or two. Raise it for a larger pool, or use `waitForCompletion: false` and follow the XO task with `io.kestra.plugin.xcpng.task.WaitForTask`. \
        When `waitTimeout` expires, the Kestra task fails but the update keeps running on XO.

        Killing the Kestra task asks XO to abort the XO task, which XO may refuse or only record. An update stopped half way can leave a host disabled, or the pool with hosts at different patch levels: \
        check the pool in Xen Orchestra before running it again.

        Required XO permission: the `rolling-update` action on the pool."""
)
@Plugin(
    examples = {
        @Example(
            title = "Patch a pool, but only when it has missing patches",
            full = true,
            code = """
                id: xcpng_rolling_update
                namespace: company.team

                tasks:
                  - id: patches
                    type: io.kestra.plugin.xcpng.pool.GetMissingPatches
                    url: https://xo.example.org
                    token: "{{ secret('XO_TOKEN') }}"
                    poolId: 6e0c5f16-923f-2971-a07d-ad1486f67309

                  - id: update
                    type: io.kestra.plugin.xcpng.pool.RollingUpdate
                    runIf: "{{ outputs.patches.size > 0 }}"
                    url: https://xo.example.org
                    token: "{{ secret('XO_TOKEN') }}"
                    poolId: 6e0c5f16-923f-2971-a07d-ad1486f67309
                    waitTimeout: PT8H
                """
        )
    }
)
public class RollingUpdate extends AbstractXoAsyncTask implements RunnableTask<XoTaskOutput> {
    @Schema(title = "Pool id", description = "Id (UUID) of the pool to update.")
    @NotNull
    @PluginProperty(group = "main")
    private Property<String> poolId;

    @Override
    protected Duration defaultWaitTimeout() {
        return Duration.ofHours(6);
    }

    @Override
    public XoTaskOutput run(RunContext runContext) throws Exception {
        var rPoolId = runContext.render(poolId).as(String.class).orElseThrow(() -> new IllegalArgumentException("'poolId' is required"));

        try (var client = connect(runContext)) {
            var taskId = XoActions.postForTaskId(client, "rolling update of pool " + rPoolId, "/pools/" + ApiClient.urlEncode(rPoolId) + "/actions/rolling_update", null);
            runContext.logger().info("Rolling update of pool {} started: its hosts are disabled and rebooted one after the other", rPoolId);
            var result = await(runContext, client, taskId);

            return XoTaskOutput.builder().taskId(result.taskId()).status(result.status()).build();
        }
    }
}
