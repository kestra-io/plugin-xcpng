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
import io.kestra.plugin.xcpng.XoConnection;
import io.kestra.plugin.xcpng.XoItems;
import io.kestra.plugin.xcpng.XoLists;
import io.kestra.plugin.xcpng.vm.AbstractVmTrigger.Change;
import io.kestra.plugin.xcpng.vm.AbstractVmTrigger.EventType;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import tech.vates.xenorchestra.client.ApiClient;
import tech.vates.xenorchestra.client.ApiException;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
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
 *
 * <p>When XO loses its connection to a pool, it drops every object of the pool from its view until it is back, the pool
 * included. So a VM that XO no longer lists is only removed once XO still has its last known pool and still does not list it;
 * without the pool, it is held as known.
 *
 * <p>An instance belongs to one trigger run and is not thread safe.
 */
final class VmWatch {
    static final String DEFAULT_FIELDS = "id,name_label,power_state";
    // XO writes an event a little after the change it reports, on another connection than the one its REST answers
    // come back on: an event read this soon after such an answer may still be older than it
    static final Duration SETTLE = Duration.ofSeconds(1);
    // XO sends one `remove` per VM of a lost pool: how long the pool is not asked again. Only its absence is remembered,
    // as holding a VM for too long is fixed by the next listing, whereas a REMOVE cannot be taken back
    private static final Duration GONE_MEMORY = Duration.ofSeconds(10);
    // fetched to know the pool of each VM, watched only when requested
    private static final String POOL = "$pool";
    private static final TypeReference<LinkedHashMap<String, Object>> MAP = new TypeReference<>() {
    };
    private static final ObjectMapper CANONICAL = JacksonMapper.ofJson().copy().configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);

    private final List<String> fields;
    private final Set<String> fetched;
    private final String filter;
    private final String nameRegex;
    private final Pattern namePattern;
    private final Logger logger;
    private Known known;
    private final Map<String, Long> goneAt = new HashMap<>();
    // when XO last answered for all the VMs, and for single ones since then
    private long listedAt;
    private final Map<String, Long> askedAt = new HashMap<>();

    private VmWatch(List<String> fields, Set<String> fetched, String filter, String nameRegex, Pattern namePattern, Logger logger) {
        this.fields = fields;
        this.fetched = fetched;
        this.filter = filter;
        this.nameRegex = nameRegex;
        this.namePattern = namePattern;
        this.logger = logger;
    }

    /**
     * The last known VMs by id: their watched fields, the pool each one is in, and those held because XO no longer has
     * that pool.
     */
    record Known(Map<String, Map<String, Object>> vms, Map<String, String> pools, Set<String> held) {
    }

    /** What XO listed: the watched VMs, and the ids of all the VMs it returned, the ones `nameRegex` leaves out included. */
    record Listed(Map<String, Map<String, Object>> vms, Map<String, String> pools, Set<String> seen) {
        // nothing to compare with: every listed VM is known, none is held
        Known asKnown() {
            return new Known(new LinkedHashMap<>(vms), new HashMap<>(pools), new HashSet<>());
        }
    }

    private enum Pool {
        PRESENT, GONE, FORBIDDEN
    }

    static VmWatch of(RunContext runContext, AbstractVmTrigger trigger) throws Exception {
        var rFields = requestedFields(runContext, trigger);
        var rNameRegex = runContext.render(XoConnection.uncached(trigger.getNameRegex())).as(String.class).orElse(null);
        var namePattern = compileNamePattern(rNameRegex);
        var rFilter = runContext.render(XoConnection.uncached(trigger.getFilter())).as(String.class).orElse(null);

        var fetched = new LinkedHashSet<>(rFields);
        if (namePattern != null) {
            fetched.add("name_label");
        }
        fetched.add(POOL);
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

    // XO sends no `add` for a VM made by `create_vm`, only an `update` if a subscribed field changed: `type` does, a few
    // seconds after the creation. Not watched unless requested, so it stays out of the output and of the comparison
    List<String> subscribedFields() {
        var subscribed = new LinkedHashSet<>(fetched);
        subscribed.add("type");
        return List.copyOf(subscribed);
    }

    // a different signature means the watch changed: the stored polling baseline no longer applies
    String signature() {
        return String.join("|", String.join(",", fields), StringUtils.defaultString(filter), StringUtils.defaultString(nameRegex));
    }

    // raw JSON: the typed SDK Vm model drops the fields it does not define, so a change to one would go unseen
    Listed fetch(XoClient client) throws ApiException {
        return fetch(client, filter);
    }

    private Listed fetch(XoClient client, String effectiveFilter) throws ApiException {
        var items = XoItems.toItems(
            XoActions.getCollection(client, "/vms", String.join(",", fetched), effectiveFilter, null),
            client.apiClient().getObjectMapper()
        );
        return watchedVms(items);
    }

    // keyed on the VM id; only the requested fields are kept so that anything else never counts as a change
    private Listed watchedVms(List<Map<String, Object>> items) {
        var vms = new LinkedHashMap<String, Map<String, Object>>();
        var pools = new HashMap<String, String>();
        var seen = new HashSet<String>();
        for (var item : items) {
            var id = item.get("id");
            if (id == null) {
                logger.warn("Skipping a VM returned without an id");
                continue;
            }
            seen.add(id.toString());
            if (!matchesName(item.get("name_label"))) {
                continue;
            }
            vms.put(id.toString(), project(item));
            if (item.get(POOL) instanceof String pool) {
                pools.put(id.toString(), pool);
            }
        }
        return new Listed(vms, pools, seen);
    }

    /**
     * What is known after a listing: the listed VMs, and the previous ones it does not have although they cannot be told
     * to be removed. Each of their pools is asked once. Nothing is changed when XO fails to answer, so that no change is lost.
     */
    Known reconcile(XoClient client, Known previous, Listed listed) throws ApiException {
        var next = listed.asKnown();
        var missing = previous.vms().keySet().stream()
            .filter(id -> !listed.seen().contains(id) && previous.pools().containsKey(id))
            .collect(Collectors.groupingBy(previous.pools()::get));
        var readAgain = new ArrayList<String>();
        for (var entry : missing.entrySet()) {
            var pool = entry.getKey();
            var ids = entry.getValue();
            switch (askPool(client, pool)) {
                case GONE -> {
                    if (ids.stream().noneMatch(previous.held()::contains)) {
                        warnHeld(pool, ids.size());
                    }
                    ids.forEach(id -> {
                        next.vms().put(id, previous.vms().get(id));
                        next.pools().put(id, pool);
                        next.held().add(id);
                    });
                }
                case PRESENT -> readAgain.addAll(ids);
                case FORBIDDEN -> {
                    // a restricted token cannot tell a lost pool from a deletion
                }
            }
        }
        // the pool may have come back between the listing and the question
        if (!readAgain.isEmpty()) {
            var again = fetch(client);
            readAgain.stream().filter(again.vms()::containsKey).forEach(id -> {
                next.vms().put(id, again.vms().get(id));
                if (again.pools().containsKey(id)) {
                    next.pools().put(id, again.pools().get(id));
                }
            });
        }
        return next;
    }

    private Pool askPool(XoClient client, String poolId) throws ApiException {
        try {
            XoActions.getObject(client, "/pools/" + ApiClient.urlEncode(poolId) + "?fields=id");
            goneAt.remove(poolId);
            return Pool.PRESENT;
        } catch (ApiException e) {
            switch (e.getCode()) {
                case 404 -> {
                    goneAt.put(poolId, System.nanoTime());
                    return Pool.GONE;
                }
                case 403 -> {
                    return Pool.FORBIDDEN;
                }
                default -> {
                    logger.warn("Cannot check whether Xen Orchestra still has pool {}, so no VM change is recorded for now", poolId);
                    throw e;
                }
            }
        }
    }

    private boolean goneRecently(String poolId) {
        var at = poolId == null ? null : goneAt.get(poolId);
        return at != null && System.nanoTime() - at < GONE_MEMORY.toNanos();
    }

    private void warnHeld(String poolId, long count) {
        logger.warn(
            "Xen Orchestra no longer has pool {} (disconnected or removed): {} VM(s) are kept as known, and no REMOVE is reported for them until the pool is back",
            poolId, count
        );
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

    // VMs of a lost pool are held: only listing again tells when one is gone for good, XO sends no event for it
    boolean holding() {
        return known != null && !known.held().isEmpty();
    }

    int baseline(XoClient client) throws ApiException {
        known = fetch(client).asKnown();
        listed();
        return known.vms().size();
    }

    // the VMs that changed since the last known state, which is what an event stream missed while it was down
    List<Change> resync(XoClient client) throws ApiException {
        var current = reconcile(client, known, fetch(client));
        var changes = diff(known.vms(), current.vms());
        known = current;
        listed();
        return changes;
    }

    // counts from the last listing of all the VMs, whatever asked for it
    Duration sinceListed() {
        return Duration.ofNanos(System.nanoTime() - listedAt);
    }

    private void listed() {
        listedAt = System.nanoTime();
        askedAt.clear();
    }

    /**
     * Folds one XO event into the last known VMs. An event that leaves the watched fields unchanged yields nothing, which is
     * also what hides the replays after a reconnect. An `add` or `update` event carries every subscribed field the VM has
     * (XO picks them from the VM), so a watched field it lacks no longer exists. XO is asked for the one VM instead of
     * trusting the event when a `filter` is set, because subscriptions cannot filter, and when the event was received too
     * close to the last answer of XO to tell that it is not older (queued while a resync listed the VMs).
     * A VM that XO no longer has is only removed as {@link #removed} allows.
     */
    Optional<Change> apply(XoClient client, String eventName, JsonNode data, long receivedAt) throws ApiException {
        // a VM starts as a template while being created: what XO says about another collection is not about a VM
        var collection = data.path("$subscription");
        if (collection.isTextual() && !"VM".equals(collection.asText())) {
            return Optional.empty();
        }
        var id = idOf(data);
        if (id == null) {
            logger.debug("Ignoring a '{}' event without a VM id", eventName);
            return Optional.empty();
        }
        var maybeOutdated = receivedAt - askedAt.getOrDefault(id, listedAt) < SETTLE.toNanos();
        // for a pool just found gone, even an event that may be outdated is not worth a request: holding is always safe
        if ("remove".equals(eventName) && (!maybeOutdated || goneRecently(known.pools().get(id)))) {
            return removed(client, id);
        }

        if (maybeOutdated || StringUtils.isNotBlank(filter) || !data.isObject()) {
            var answer = askVm(client, id);
            if (answer.vms().containsKey(id)) {
                return store(id, answer.vms().get(id), answer.pools().get(id));
            }
            // returned but left out by `nameRegex`: it exists, so this is no lost pool
            return answer.seen().contains(id) ? forget(id) : removed(client, id);
        }
        var payload = JacksonMapper.ofJson().convertValue(data, MAP);
        if (!matchesName(payload.get("name_label"))) {
            return forget(id);
        }
        return store(id, project(payload), payload.get(POOL) instanceof String pool ? pool : null);
    }

    private Listed askVm(XoClient client, String id) throws ApiException {
        var answer = fetch(client, forVm(id));
        askedAt.put(id, System.nanoTime());
        return answer;
    }

    // XO no longer has the VM, or no longer matches it with `filter`
    private Optional<Change> removed(XoClient client, String id) throws ApiException {
        var pool = known.pools().get(id);
        if (!known.vms().containsKey(id) || pool == null) {
            return forget(id);
        }
        switch (goneRecently(pool) ? Pool.GONE : askPool(client, pool)) {
            case GONE -> {
                if (known.held().stream().map(known.pools()::get).noneMatch(pool::equals)) {
                    warnHeld(pool, known.pools().values().stream().filter(pool::equals).count());
                }
                known.held().add(id);
                return Optional.empty();
            }
            case PRESENT -> {
                // the pool may have come back since XO reported the VM as gone
                var answer = askVm(client, id);
                return answer.vms().containsKey(id) ? store(id, answer.vms().get(id), answer.pools().get(id)) : forget(id);
            }
            default -> {
                return forget(id);
            }
        }
    }

    private Optional<Change> store(String id, Map<String, Object> vm, String pool) {
        if (pool != null) {
            known.pools().put(id, pool);
            goneAt.remove(pool);
        }
        known.held().remove(id);
        var before = known.vms().put(id, vm);
        if (before == null) {
            return Optional.of(new Change(id, EventType.ADD, vm));
        }
        return sameState(before, vm) ? Optional.empty() : Optional.of(new Change(id, EventType.UPDATE, vm));
    }

    private Optional<Change> forget(String id) {
        known.pools().remove(id);
        known.held().remove(id);
        var last = known.vms().remove(id);
        return last == null ? Optional.empty() : Optional.of(new Change(id, EventType.REMOVE, last));
    }

    // the XO filter ANDs its terms: the user's filter, grouped, then this VM
    private String forVm(String id) {
        var byId = "id:" + id;
        return StringUtils.isBlank(filter) ? byId : "(" + filter + ") " + byId;
    }

    private static String idOf(JsonNode data) {
        var id = data.isTextual() ? data : data.path("id");
        return id.isTextual() && !id.asText().isBlank() ? id.asText() : null;
    }
}
