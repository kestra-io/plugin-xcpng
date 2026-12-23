package io.kestra.plugin.xcpng.vm;

import io.kestra.core.models.annotations.Example;
import io.kestra.core.models.annotations.Plugin;
import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.conditions.ConditionContext;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.triggers.PollingTriggerInterface;
import io.kestra.core.models.triggers.TriggerContext;
import io.kestra.core.models.triggers.TriggerEvaluationResult;
import io.kestra.core.models.triggers.TriggerOutput;
import io.kestra.core.models.triggers.TriggerService;
import io.kestra.core.storages.kv.KVValueAndMetadata;
import io.kestra.plugin.xcpng.XoClientFactory;
import io.kestra.plugin.xcpng.XoConnection;
import io.kestra.plugin.xcpng.XoErrors;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Builder;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.ToString;
import lombok.experimental.SuperBuilder;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

@SuperBuilder
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
@Schema(
    title = "Trigger a flow when VMs are added, updated or removed",
    description = """
        Polls `GET /vms` every `interval` and starts one execution with the VMs that changed since the previous poll. VMs are compared by id, so a rename is an update and not a removal plus an addition. \
        An update is a change in one of the requested `fields` only: other attributes are not fetched, so they never trigger anything.

        The VMs of the previous poll are kept in the namespace KV store under a key prefixed `xcpng_vm_trigger_`, and advanced on every poll, even when no event matches `eventType`. \
        The first poll records that baseline and does not fire, unless `emitOnFirstRun` is `true`. Changing `filter`, `fields` or `nameRegex` records a new baseline instead of reporting the difference. \
        A VM that stops matching `filter` or `nameRegex` is reported as `REMOVE`.

        **A lost pool is not a deletion.** When XO loses its connection to a pool, it drops all the objects of that pool until it is back. Before reporting a `REMOVE`, \
        the trigger checks that XO still has the last known pool of the VM. If it does not, the VM stays in the stored state, nothing is reported and a `WARN` names the pool. \
        Once the pool is back, such a VM is reported as `UPDATE` if it changed and `REMOVE` if it is gone. So a pool removed for good from XO never yields `REMOVE` for its VMs. \
        A `REMOVE` can also mean that the VM left `filter` or `nameRegex`: check that the VM is really gone before any destructive action.

        Only VMs already known are protected. A pool that XO has not connected when the baseline is recorded, at the first poll or when it is recorded again (after a change of `filter`, `fields` or `nameRegex`, or an unreadable stored state), is not in it: \
        when the pool comes back, each of its VMs is reported as `ADD`.

        This is a polling trigger: a change that is undone between two polls is not seen. Use `io.kestra.plugin.xcpng.vm.RealtimeTrigger` to react as the changes happen. \
        The state grows with the number of VMs and `fields`, so ask only for what you compare.

        Required XO permission: read access to the VMs and to their pools. When reading a pool answers `403`, \
        a lost pool cannot be told from a deletion and its VMs are reported as `REMOVE`."""
)
@Plugin(
    examples = {
        @Example(
            title = "Notify when a VM is created or deleted",
            full = true,
            code = """
                id: xcpng_vm_changes
                namespace: company.team

                triggers:
                  - id: vm_changes
                    type: io.kestra.plugin.xcpng.vm.Trigger
                    url: https://xo.example.org
                    token: "{{ secret('XO_TOKEN') }}"
                    interval: PT1M
                    eventType:
                      - ADD
                      - REMOVE

                tasks:
                  - id: log
                    type: io.kestra.plugin.core.log.Log
                    message: "{{ trigger.size }} VM change(s): {{ trigger.vms }}"
                """
        ),
        @Example(
            title = "React when production VMs change power state",
            full = true,
            code = """
                id: xcpng_power_state_changes
                namespace: company.team

                triggers:
                  - id: power_changes
                    type: io.kestra.plugin.xcpng.vm.Trigger
                    url: https://xo.example.org
                    token: "{{ secret('XO_TOKEN') }}"
                    interval: PT30S
                    filter: "tags:prod"
                    fields:
                      - id
                      - name_label
                      - power_state
                    nameRegex: "^web-"
                    eventType:
                      - UPDATE

                tasks:
                  - id: log
                    type: io.kestra.plugin.core.log.Log
                    message: "Power state changed: {{ trigger.vms }}"
                """
        )
    }
)
public class Trigger extends AbstractVmTrigger implements PollingTriggerInterface, TriggerOutput<Trigger.Output> {
    private static final String STATE_KEY_PREFIX = "xcpng_vm_trigger_";

    @Schema(
        title = "Polling interval",
        description = """
            How often Xen Orchestra is polled. Defaults to 1 minute."""
    )
    @Builder.Default
    @PluginProperty(group = "execution")
    private Duration interval = Duration.ofSeconds(60);

    @Schema(
        title = "Fire on the first poll",
        description = """
            When `true`, the VMs that exist at the first poll are reported as `ADD`. Defaults to `false`: the first poll only records the baseline."""
    )
    @Builder.Default
    @PluginProperty(group = "advanced")
    private Property<Boolean> emitOnFirstRun = Property.ofValue(false);

    @Override
    public Optional<TriggerEvaluationResult> eval(ConditionContext conditionContext, TriggerContext context) throws Exception {
        var runContext = conditionContext.getRunContext();
        var logger = runContext.logger();

        var watch = VmWatch.of(runContext, this);
        var rEventTypes = renderedEventTypes(runContext);
        var rEmitOnFirstRun = runContext.render(emitOnFirstRun).as(Boolean.class).orElse(false);

        var signature = watch.signature();
        var kv = runContext.namespaceKv(context.getNamespace());
        var stateKey = stateKey(context);
        var previous = loadState(kv.getValue(stateKey).map(value -> value.value()).orElse(null), signature, logger);

        VmWatch.Known current;
        try (var client = XoClientFactory.create(XoConnection.of(runContext, this))) {
            current = XoErrors.call("list /vms", StringUtils.isNotBlank(watch.filter()), () -> {
                var listed = watch.fetch(client);
                return previous.isPresent() ? watch.reconcile(client, previous.get(), listed) : listed.asKnown();
            });
        }

        List<Change> changes;
        if (previous.isPresent()) {
            changes = VmWatch.diff(previous.get().vms(), current.vms());
        } else {
            changes = rEmitOnFirstRun && !kv.exists(stateKey) ? VmWatch.diff(Map.of(), current.vms()) : List.of();
            logger.info("Recorded the baseline of {} VM(s)", current.vms().size());
        }
        // an unchanged poll leaves the stored baseline identical, so skip rewriting it; pools and held VMs can change on their own
        if (previous.isEmpty() || !changes.isEmpty() || !previous.get().pools().equals(current.pools()) || !previous.get().held().equals(current.held())) {
            kv.put(stateKey, new KVValueAndMetadata(null, Map.of("signature", signature, "vms", current.vms(), "pools", current.pools(), "held", List.copyOf(current.held()))));
        }

        var matching = changes.stream().filter(change -> rEventTypes.contains(change.getEventType())).toList();
        if (matching.isEmpty()) {
            logger.debug("{} VM change(s), none matching the requested event types", changes.size());
            return Optional.empty();
        }

        logger.info("{} VM change(s) to report", matching.size());
        return Optional.of(TriggerService.generateEvaluationResult(this, conditionContext, Output.builder().vms(matching).size(matching.size()).build()));
    }

    @SuppressWarnings("unchecked")
    private static Optional<VmWatch.Known> loadState(Object stored, String signature, Logger logger) {
        if (stored == null) {
            return Optional.empty();
        }
        if (!(stored instanceof Map<?, ?> state) || !(state.get("vms") instanceof Map<?, ?> vms)) {
            logger.warn("Ignoring an unreadable VM trigger state, recording a new baseline");
            return Optional.empty();
        }
        if (!signature.equals(state.get("signature"))) {
            logger.info("The trigger 'filter', 'fields' or 'nameRegex' changed, recording a new baseline instead of reporting differences");
            return Optional.empty();
        }
        // a state written before the pools were kept has neither: its VMs have no known pool
        var pools = state.get("pools") instanceof Map<?, ?> map ? (Map<String, String>) map : Map.<String, String>of();
        var held = state.get("held") instanceof List<?> list ? Set.copyOf((List<String>) list) : Set.<String>of();
        return Optional.of(new VmWatch.Known((Map<String, Map<String, Object>>) vms, pools, held));
    }

    // length-prefixed so that ("ab", "c") and ("a", "bc") cannot share a key
    private static String stateKey(TriggerContext context) {
        return STATE_KEY_PREFIX + context.getFlowId().length() + "_" + context.getFlowId() + "_" + context.getTriggerId().length() + "_" + context.getTriggerId();
    }

    @Builder
    @Getter
    public static class Output implements io.kestra.core.models.tasks.Output {
        @Schema(
            title = "Changed VMs",
            description = """
                The VMs that were added, updated or removed, with their event type."""
        )
        private final List<Change> vms;

        @Schema(
            title = "Number of changes",
            description = """
                Number of entries in `vms`."""
        )
        private final Integer size;
    }
}
