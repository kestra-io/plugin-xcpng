package io.kestra.plugin.xcpng.vm;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import io.kestra.core.runners.RunContext;
import io.kestra.core.serializers.JacksonMapper;
import io.kestra.core.utils.RegexUtils;
import io.kestra.plugin.xcpng.XoActions;
import io.kestra.plugin.xcpng.XoClient;
import io.kestra.plugin.xcpng.XoItems;
import io.kestra.plugin.xcpng.XoLists;
import io.kestra.plugin.xcpng.vm.AbstractVmTrigger.Change;
import io.kestra.plugin.xcpng.vm.AbstractVmTrigger.EventType;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import tech.vates.xenorchestra.client.ApiException;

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

/**
 * What the polling and the realtime VM triggers share: the rendered watch settings, the fetch of the watched VMs
 * and the diff by VM id. The realtime trigger also keeps the last known VMs here and folds each XO event into them.
 * An instance belongs to one trigger run and is not thread safe.
 */
final class VmWatch {
    static final String DEFAULT_FIELDS = "id,name_label,power_state";
    private static final TypeReference<LinkedHashMap<String, Object>> MAP = new TypeReference<>() {
    };
    private static final ObjectMapper CANONICAL = JacksonMapper.ofJson().copy().configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);

    private final List<String> fields;
    private final Set<String> fetched;
    private final String filter;
    private final String nameRegex;
    private final Pattern namePattern;
    private final Logger logger;
    private Map<String, Map<String, Object>> known;

    private VmWatch(List<String> fields, Set<String> fetched, String filter, String nameRegex, Pattern namePattern, Logger logger) {
        this.fields = fields;
        this.fetched = fetched;
        this.filter = filter;
        this.nameRegex = nameRegex;
        this.namePattern = namePattern;
        this.logger = logger;
    }

    static VmWatch of(RunContext runContext, AbstractVmTrigger trigger) throws Exception {
        var rFields = requestedFields(runContext, trigger);
        var rNameRegex = runContext.render(trigger.getNameRegex()).as(String.class).orElse(null);
        var namePattern = compileNamePattern(rNameRegex);
        var rFilter = runContext.render(trigger.getFilter()).as(String.class).orElse(null);

        var fetched = new LinkedHashSet<>(rFields);
        if (namePattern != null) {
            fetched.add("name_label");
        }
        return new VmWatch(rFields, fetched, rFilter, rNameRegex, namePattern, runContext.logger());
    }

    private static List<String> requestedFields(RunContext runContext, AbstractVmTrigger trigger) throws Exception {
        var rFields = XoLists.render(runContext, trigger.getFields(), String.class, "fields").stream()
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

    String filter() {
        return filter;
    }

    // `name_label` is fetched on top of the watched fields when it is only needed to match `nameRegex`
    List<String> fetchedFields() {
        return List.copyOf(fetched);
    }

    // a different signature means the watch changed: the stored polling baseline no longer applies
    String signature() {
        return String.join("|", String.join(",", fields), StringUtils.defaultString(filter), StringUtils.defaultString(nameRegex));
    }

    // raw JSON: the typed SDK Vm model drops the fields it does not define, so a change to one would go unseen
    Map<String, Map<String, Object>> fetch(XoClient client) throws ApiException {
        return fetch(client, filter);
    }

    private Map<String, Map<String, Object>> fetch(XoClient client, String effectiveFilter) throws ApiException {
        var items = XoItems.toItems(
            XoActions.getCollection(client, "/vms", String.join(",", fetched), effectiveFilter, null),
            client.apiClient().getObjectMapper()
        );
        return watchedVms(items);
    }

    // keyed on the VM id; only the requested fields are kept so that anything else never counts as a change
    Map<String, Map<String, Object>> watchedVms(List<Map<String, Object>> items) {
        var vms = new LinkedHashMap<String, Map<String, Object>>();
        for (var item : items) {
            var id = item.get("id");
            if (id == null) {
                logger.warn("Skipping a VM returned without an id");
                continue;
            }
            if (!matchesName(item.get("name_label"))) {
                continue;
            }
            vms.put(id.toString(), project(item));
        }
        return vms;
    }

    private boolean matchesName(Object name) {
        return namePattern == null || (name instanceof String label && RegexUtils.matcher(namePattern, label).find());
    }

    private Map<String, Object> project(Map<String, Object> item) {
        var watched = new LinkedHashMap<String, Object>();
        fields.stream().filter(item::containsKey).forEach(field -> watched.put(field, item.get(field)));
        return watched;
    }

    static List<Change> diff(Map<String, Map<String, Object>> previous, Map<String, Map<String, Object>> current) {
        var changes = new ArrayList<Change>();
        current.forEach((id, vm) -> {
            var before = previous.get(id);
            if (before == null) {
                changes.add(new Change(id, EventType.ADD, vm));
            } else if (!sameState(before, vm)) {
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
    private static boolean sameState(Map<String, Object> before, Map<String, Object> after) {
        return canonical(before).equals(canonical(after));
    }

    private static String canonical(Map<String, Object> vm) {
        try {
            return CANONICAL.writeValueAsString(vm);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot compare VM " + vm.get("id") + ": " + e.getMessage(), e);
        }
    }

    // --- realtime: the last known VMs, kept up to date from XO events and from resyncs ---

    boolean hasBaseline() {
        return known != null;
    }

    int baseline(XoClient client) throws ApiException {
        known = new LinkedHashMap<>(fetch(client));
        return known.size();
    }

    // the VMs that changed since the last known state, which is what an event stream missed while it was down
    List<Change> resync(XoClient client) throws ApiException {
        var current = fetch(client);
        var changes = diff(known, current);
        known = new LinkedHashMap<>(current);
        return changes;
    }

    /**
     * Folds one XO event into the last known VMs. An event that leaves the watched fields unchanged yields nothing, which is
     * also what hides the replays after a reconnect. XO subscriptions cannot filter, so with a `filter`, or when the event
     * does not carry what is needed to decide (every watched field of a VM not seen yet, the name for `nameRegex`), XO is
     * asked for that one VM.
     */
    Optional<Change> apply(XoClient client, String eventName, JsonNode data) throws ApiException {
        var id = idOf(data);
        if (id == null) {
            logger.debug("Ignoring a '{}' event without a VM id", eventName);
            return Optional.empty();
        }
        if ("remove".equals(eventName)) {
            return removed(id);
        }

        var before = known.get(id);
        var payload = data.isObject() ? project(JacksonMapper.ofJson().convertValue(data, MAP)) : Map.<String, Object>of();
        var complete = fetched.stream().allMatch(data::has);

        Map<String, Object> next;
        if (StringUtils.isNotBlank(filter) || (!complete && (before == null || namePattern != null))) {
            next = fetch(client, forVm(id)).get(id);
        } else if (namePattern != null) {
            next = matchesName(data.path("name_label").asText(null)) ? payload : null;
        } else {
            next = before == null ? payload : merged(before, payload);
        }
        if (next == null) {
            return removed(id);
        }

        known.put(id, next);
        if (before == null) {
            return Optional.of(new Change(id, EventType.ADD, next));
        }
        return sameState(before, next) ? Optional.empty() : Optional.of(new Change(id, EventType.UPDATE, next));
    }

    private Optional<Change> removed(String id) {
        var last = known.remove(id);
        return last == null ? Optional.empty() : Optional.of(new Change(id, EventType.REMOVE, last));
    }

    // the XO filter ANDs its terms: the user's filter, grouped, then this VM
    private String forVm(String id) {
        var byId = "id:" + id;
        return StringUtils.isBlank(filter) ? byId : "(" + filter + ") " + byId;
    }

    private static Map<String, Object> merged(Map<String, Object> before, Map<String, Object> payload) {
        var merged = new LinkedHashMap<>(before);
        merged.putAll(payload);
        return merged;
    }

    private static String idOf(JsonNode data) {
        var id = data.isTextual() ? data : data.path("id");
        return id.isTextual() && !id.asText().isBlank() ? id.asText() : null;
    }
}
