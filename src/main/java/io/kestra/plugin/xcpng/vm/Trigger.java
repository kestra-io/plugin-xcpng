package io.kestra.plugin.xcpng.vm;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import io.kestra.core.models.annotations.Example;
import io.kestra.core.models.annotations.Plugin;
import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.conditions.ConditionContext;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.triggers.AbstractTrigger;
import io.kestra.core.models.triggers.PollingTriggerInterface;
import io.kestra.core.models.triggers.TriggerContext;
import io.kestra.core.models.triggers.TriggerEvaluationResult;
import io.kestra.core.models.triggers.TriggerOutput;
import io.kestra.core.models.triggers.TriggerService;
import io.kestra.core.runners.RunContext;
import io.kestra.core.serializers.JacksonMapper;
import io.kestra.core.storages.kv.KVValueAndMetadata;
import io.kestra.core.utils.RegexUtils;
import io.kestra.plugin.xcpng.XoActions;
import io.kestra.plugin.xcpng.XoClientFactory;
import io.kestra.plugin.xcpng.XoConnection;
import io.kestra.plugin.xcpng.XoConnectionInterface;
import io.kestra.plugin.xcpng.XoErrors;
import io.kestra.plugin.xcpng.XoItems;
import io.kestra.plugin.xcpng.XoLists;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import lombok.Builder;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.ToString;
import lombok.experimental.SuperBuilder;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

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

        This is a polling trigger: a change that is undone between two polls is not seen. Realtime events are not supported yet. \
        The state grows with the number of VMs and `fields`, so ask only for what you compare.

        Required XO permission: read access to the VMs."""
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
public class Trigger extends AbstractTrigger implements PollingTriggerInterface, TriggerOutput<Trigger.Output>, XoConnectionInterface {
    static final String DEFAULT_FIELDS = "id,name_label,power_state";
    private static final String STATE_KEY_PREFIX = "xcpng_vm_trigger_";
    private static final ObjectMapper CANONICAL = JacksonMapper.ofJson().copy().configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);

    public enum EventType {
        ADD,
        UPDATE,
        REMOVE
    }

    @Schema(
        title = "Polling interval",
        description = """
            How often Xen Orchestra is polled. Defaults to 1 minute."""
    )
    @Builder.Default
    @PluginProperty(group = "execution")
    private Duration interval = Duration.ofSeconds(60);

    @Schema(
        title = "Xen Orchestra URL",
        description = """
            Base URL of Xen Orchestra, for example `https://xo.example.org`. The `/rest/v0` suffix and a trailing slash are optional."""
    )
    @NotNull
    @PluginProperty(group = "connection")
    private Property<String> url;

    @Schema(
        title = "Authentication token",
        description = """
            XO authentication token, sent as the `authenticationToken` cookie. Preferred over a username and password because it is revocable. \
            Set either `token` or `username` and `password`, not both. A non-admin token is limited by its XO ACLs and RBAC privileges."""
    )
    @PluginProperty(secret = true, group = "connection")
    @ToString.Exclude
    private Property<String> token;

    @Schema(
        title = "Username",
        description = """
            XO user name for basic authentication. Use together with `password`, and not with `token`."""
    )
    @PluginProperty(group = "connection")
    private Property<String> username;

    @Schema(
        title = "Password",
        description = """
            XO password for basic authentication. Use together with `username`, and not with `token`."""
    )
    @PluginProperty(secret = true, group = "connection")
    @ToString.Exclude
    private Property<String> password;

    @Schema(
        title = "Skip TLS verification",
        description = """
            When `true`, the TLS certificate chain and host name are not checked for the calls of this trigger. Unsafe: only use it for a self-signed Xen Orchestra \
            appliance you trust, or add its CA to the worker's trust store instead. Defaults to `false`."""
    )
    @Builder.Default
    @PluginProperty(group = "connection")
    private Property<Boolean> insecure = Property.ofValue(false);

    @Schema(
        title = "XO filter",
        description = """
            XO live-filter expression applied by the server, for example `power_state:Running tags:prod`."""
    )
    @PluginProperty(group = "processing")
    private Property<String> filter;

    @Schema(
        title = "Fields to watch",
        description = """
            XO fields to fetch and compare, as a YAML list. `id` is always added. A VM is reported as updated when one of these fields changes. \
            Defaults to `id`, `name_label` and `power_state`."""
    )
    @PluginProperty(group = "processing")
    private Property<List<String>> fields;

    @Schema(
        title = "VM name pattern",
        description = """
            Regular expression searched in the VM `name_label`, for example `^web-`. Anchor it with `^` and `$` to match the whole name. Only the VMs whose name matches are watched."""
    )
    @PluginProperty(group = "processing")
    private Property<String> nameRegex;

    @Schema(
        title = "Event types",
        description = """
            Events that start an execution, among `ADD`, `UPDATE` and `REMOVE`. Defaults to all three."""
    )
    @Builder.Default
    @PluginProperty(group = "processing")
    private Property<List<EventType>> eventType = Property.ofValue(List.of(EventType.ADD, EventType.UPDATE, EventType.REMOVE));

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

        var rFields = requestedFields(runContext);
        var rNameRegex = runContext.render(nameRegex).as(String.class).orElse(null);
        var namePattern = compileNamePattern(rNameRegex);
        var rFilter = runContext.render(filter).as(String.class).orElse(null);
        var rEventTypes = Set.copyOf(XoLists.render(runContext, eventType, EventType.class, "eventType"));
        var rEmitOnFirstRun = runContext.render(emitOnFirstRun).as(Boolean.class).orElse(false);

        var fetched = new LinkedHashSet<>(rFields);
        if (namePattern != null) {
            fetched.add("name_label");
        }

        List<Map<String, Object>> items;
        try (var client = XoClientFactory.create(XoConnection.of(runContext, this))) {
            // raw JSON: the typed SDK Vm model drops the fields it does not define, so a change to one would go unseen
            items = XoItems.toItems(
                XoErrors.call("list /vms", StringUtils.isNotBlank(rFilter), () -> XoActions.getCollection(client, "/vms", String.join(",", fetched), rFilter, null)),
                client.apiClient().getObjectMapper()
            );
        }
        var current = watchedVms(items, rFields, namePattern, logger);

        var signature = String.join("|", String.join(",", rFields), StringUtils.defaultString(rFilter), StringUtils.defaultString(rNameRegex));
        var kv = runContext.namespaceKv(context.getNamespace());
        var stateKey = stateKey(context);
        var previous = loadState(kv.getValue(stateKey).map(value -> value.value()).orElse(null), signature, logger);

        List<Change> changes;
        if (previous.isPresent()) {
            changes = diff(previous.get(), current);
        } else {
            changes = rEmitOnFirstRun && !kv.exists(stateKey) ? diff(Map.of(), current) : List.of();
            logger.info("Recorded the baseline of {} VM(s)", current.size());
        }
        // an unchanged poll leaves the stored baseline identical, so skip rewriting it
        if (previous.isEmpty() || !changes.isEmpty()) {
            kv.put(stateKey, new KVValueAndMetadata(null, Map.of("signature", signature, "vms", current)));
        }

        var matching = changes.stream().filter(change -> rEventTypes.contains(change.getEventType())).toList();
        if (matching.isEmpty()) {
            logger.debug("{} VM change(s), none matching the requested event types", changes.size());
            return Optional.empty();
        }

        logger.info("{} VM change(s) to report", matching.size());
        return Optional.of(TriggerService.generateEvaluationResult(this, conditionContext, Output.builder().vms(matching).size(matching.size()).build()));
    }

    private List<String> requestedFields(RunContext runContext) throws Exception {
        var rFields = XoLists.render(runContext, fields, String.class, "fields").stream()
            .flatMap(entry -> Arrays.stream(entry.split(",")))
            .map(String::trim)
            .filter(field -> !field.isEmpty())
            .collect(Collectors.toCollection(LinkedHashSet::new));
        if (rFields.isEmpty()) {
            rFields.addAll(Arrays.asList(DEFAULT_FIELDS.split(",")));
        }
        rFields.add("id");
        return List.copyOf(rFields);
    }

    private static Pattern compileNamePattern(String rNameRegex) {
        if (StringUtils.isBlank(rNameRegex)) {
            return null;
        }
        if (!RegexUtils.isSafeUserRegex(rNameRegex)) {
            var reason = RegexUtils.syntaxError(rNameRegex).orElse("it is too long or too complex");
            throw new IllegalArgumentException("Invalid 'nameRegex' '" + rNameRegex + "': " + reason);
        }
        return Pattern.compile(rNameRegex);
    }

    // keyed on the VM id; only the requested fields are kept so that anything else never counts as a change
    private static Map<String, Map<String, Object>> watchedVms(List<Map<String, Object>> items, List<String> requested, Pattern namePattern, Logger logger) {
        var vms = new LinkedHashMap<String, Map<String, Object>>();
        for (var item : items) {
            var id = item.get("id");
            if (id == null) {
                logger.warn("Skipping a VM returned without an id");
                continue;
            }
            if (namePattern != null && !(item.get("name_label") instanceof String name && RegexUtils.matcher(namePattern, name).find())) {
                continue;
            }
            var watched = new LinkedHashMap<String, Object>();
            requested.stream().filter(item::containsKey).forEach(field -> watched.put(field, item.get(field)));
            vms.put(id.toString(), watched);
        }
        return vms;
    }

    @SuppressWarnings("unchecked")
    private static Optional<Map<String, Map<String, Object>>> loadState(Object stored, String signature, Logger logger) {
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
        return Optional.of((Map<String, Map<String, Object>>) vms);
    }

    // length-prefixed so that ("ab", "c") and ("a", "bc") cannot share a key
    private static String stateKey(TriggerContext context) {
        return STATE_KEY_PREFIX + context.getFlowId().length() + "_" + context.getFlowId() + "_" + context.getTriggerId().length() + "_" + context.getTriggerId();
    }

    static List<Change> diff(Map<String, Map<String, Object>> previous, Map<String, Map<String, Object>> current) {
        var changes = new ArrayList<Change>();
        current.forEach((id, vm) -> {
            var before = previous.get(id);
            if (before == null) {
                changes.add(new Change(id, EventType.ADD, vm));
            } else if (!canonical(before).equals(canonical(vm))) {
                changes.add(new Change(id, EventType.UPDATE, vm));
            }
        });
        previous.entrySet().stream()
            .filter(entry -> !current.containsKey(entry.getKey()))
            .sorted(Map.Entry.comparingByKey())
            .forEach(entry -> changes.add(new Change(entry.getKey(), EventType.REMOVE, entry.getValue())));
        return List.copyOf(changes);
    }

    // numbers read back from the KV store may be Integer or Long, and map order is not meaningful
    private static String canonical(Map<String, Object> vm) {
        try {
            return CANONICAL.writeValueAsString(vm);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot compare VM " + vm.get("id") + ": " + e.getMessage(), e);
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    @NoArgsConstructor
    public static class Change {
        @Schema(
            title = "VM id",
            description = """
                Id of the VM that changed."""
        )
        private String id;

        @Schema(
            title = "Event type",
            description = """
                `ADD`, `UPDATE` or `REMOVE`."""
        )
        private EventType eventType;

        @Schema(
            title = "VM fields",
            description = """
                The watched fields of the VM, as of this poll. For `REMOVE`, their last known values."""
        )
        private Map<String, Object> vm;

        Change(String id, EventType eventType, Map<String, Object> vm) {
            this.id = id;
            this.eventType = eventType;
            this.vm = vm;
        }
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
