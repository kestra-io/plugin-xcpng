package io.kestra.plugin.xcpng.vm;

import io.kestra.core.models.triggers.TriggerEvaluationResult;
import io.kestra.core.storages.kv.KVEntry;
import io.kestra.core.storages.kv.KVStore;
import io.kestra.core.storages.kv.KVValueAndMetadata;
import io.kestra.core.utils.TestsUtils;
import io.kestra.plugin.xcpng.AbstractXoStubTest;
import io.kestra.plugin.xcpng.XoStubServer.Response;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertThrows;

class TriggerTest extends AbstractXoStubTest {
    private final AtomicReference<Response> vms = new AtomicReference<>();

    private static Response vmList(String... vmsJson) {
        return Response.json(200, "[" + String.join(",", vmsJson) + "]");
    }

    private static String vm(String id, String name, String powerState) {
        return "{\"id\":\"" + id + "\",\"name_label\":\"" + name + "\",\"power_state\":\"" + powerState + "\"}";
    }

    private Trigger.TriggerBuilder<?, ?> trigger() {
        stub.on("GET", "/vms", request -> vms.get());
        return Trigger.builder().id(id()).type(Trigger.class.getName()).url(prop(stub.url())).token(prop(TOKEN));
    }

    // one trigger instance is polled several times, as the scheduler does: only the KV store links the polls
    private Optional<TriggerEvaluationResult> poll(Trigger trigger, Response response) throws Exception {
        vms.set(response);
        var mock = TestsUtils.mockTrigger(runContextFactory, trigger);
        return trigger.eval(mock.getKey(), mock.getValue().context());
    }

    private Optional<TriggerEvaluationResult> poll(Trigger trigger, TriggerContextHolder holder, Response response) throws Exception {
        vms.set(response);
        return trigger.eval(holder.conditionContext(), holder.triggerContext());
    }

    private record TriggerContextHolder(io.kestra.core.models.conditions.ConditionContext conditionContext, io.kestra.core.models.triggers.TriggerContext triggerContext) {
    }

    private TriggerContextHolder context(Trigger trigger) {
        var mock = TestsUtils.mockTrigger(runContextFactory, trigger);
        return new TriggerContextHolder(mock.getKey(), mock.getValue().context());
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> changes(Optional<TriggerEvaluationResult> result) {
        return (List<Map<String, Object>>) result.orElseThrow().trigger().getVariables().get("vms");
    }

    private static List<String> summary(Optional<TriggerEvaluationResult> result) {
        return changes(result).stream().map(change -> change.get("eventType") + ":" + change.get("id")).toList();
    }

    @Test
    void the_first_poll_records_the_baseline_and_does_not_fire() throws Exception {
        var trigger = trigger().build();

        var result = poll(trigger, vmList(vm("vm-1", "web-01", "Running"), vm("vm-2", "db-01", "Halted")));

        assertThat(result.isPresent(), is(false));
    }

    @Test
    void an_unchanged_estate_does_not_fire() throws Exception {
        var trigger = trigger().build();
        var holder = context(trigger);

        poll(trigger, holder, vmList(vm("vm-1", "web-01", "Running")));
        var second = poll(trigger, holder, vmList(vm("vm-1", "web-01", "Running")));

        assertThat(second.isPresent(), is(false));
    }

    @Test
    void a_new_vm_is_reported_as_added_with_its_fields() throws Exception {
        var trigger = trigger().build();
        var holder = context(trigger);
        poll(trigger, holder, vmList(vm("vm-1", "web-01", "Running")));

        var result = poll(trigger, holder, vmList(vm("vm-1", "web-01", "Running"), vm("vm-2", "web-02", "Halted")));

        assertThat(summary(result), contains("ADD:vm-2"));
        assertThat(changes(result).getFirst().get("vm"), is(Map.of("id", "vm-2", "name_label", "web-02", "power_state", "Halted")));
        assertThat(result.orElseThrow().trigger().getVariables().get("size"), is(1));
    }

    @Test
    void a_changed_field_is_reported_as_updated() throws Exception {
        var trigger = trigger().build();
        var holder = context(trigger);
        poll(trigger, holder, vmList(vm("vm-1", "web-01", "Running")));

        var result = poll(trigger, holder, vmList(vm("vm-1", "web-01", "Halted")));

        assertThat(summary(result), contains("UPDATE:vm-1"));
        assertThat(((Map<?, ?>) changes(result).getFirst().get("vm")).get("power_state"), is("Halted"));
    }

    @Test
    void a_missing_vm_is_reported_as_removed_with_its_last_known_fields() throws Exception {
        var trigger = trigger().build();
        var holder = context(trigger);
        poll(trigger, holder, vmList(vm("vm-1", "web-01", "Running"), vm("vm-2", "db-01", "Halted")));

        var result = poll(trigger, holder, vmList(vm("vm-1", "web-01", "Running")));

        assertThat(summary(result), contains("REMOVE:vm-2"));
        assertThat(((Map<?, ?>) changes(result).getFirst().get("vm")).get("name_label"), is("db-01"));
    }

    @Test
    void a_rename_keeps_the_id_and_is_an_update_not_a_removal_and_an_addition() throws Exception {
        var trigger = trigger().build();
        var holder = context(trigger);
        poll(trigger, holder, vmList(vm("vm-1", "web-01", "Running")));

        var result = poll(trigger, holder, vmList(vm("vm-1", "web-renamed", "Running")));

        assertThat(summary(result), contains("UPDATE:vm-1"));
    }

    @Test
    void a_field_that_is_not_requested_never_counts_as_a_change() throws Exception {
        var trigger = trigger().fields(prop(List.of("power_state"))).build();
        var holder = context(trigger);
        poll(trigger, holder, vmList(vm("vm-1", "web-01", "Running")));

        var renamed = poll(trigger, holder, vmList(vm("vm-1", "web-renamed", "Running")));
        var halted = poll(trigger, holder, vmList(vm("vm-1", "web-renamed", "Halted")));

        assertThat(renamed.isPresent(), is(false));
        assertThat(summary(halted), contains("UPDATE:vm-1"));
        assertThat(((Map<?, ?>) changes(halted).getFirst().get("vm")).keySet(), contains("power_state", "id"));
    }

    @Test
    void a_field_unknown_to_the_sdk_model_is_watched_and_fires_an_update() throws Exception {
        var trigger = trigger().fields(prop(List.of("some_xo_only_field"))).build();
        var holder = context(trigger);
        poll(trigger, holder, vmList("{\"id\":\"vm-1\",\"some_xo_only_field\":\"a\"}"));

        var unchanged = poll(trigger, holder, vmList("{\"id\":\"vm-1\",\"some_xo_only_field\":\"a\"}"));
        var changed = poll(trigger, holder, vmList("{\"id\":\"vm-1\",\"some_xo_only_field\":{\"nested\":1}}"));

        assertThat(unchanged.isPresent(), is(false));
        assertThat(summary(changed), contains("UPDATE:vm-1"));
        assertThat(((Map<?, ?>) changes(changed).getFirst().get("vm")).get("some_xo_only_field"), is(Map.of("nested", 1)));
    }

    @Test
    void the_event_type_filter_only_limits_what_fires_and_the_state_still_advances() throws Exception {
        var onlyUpdates = trigger().eventType(prop(List.of(Trigger.EventType.UPDATE))).build();
        var holder = context(onlyUpdates);
        poll(onlyUpdates, holder, vmList(vm("vm-1", "web-01", "Running")));

        var added = poll(onlyUpdates, holder, vmList(vm("vm-1", "web-01", "Running"), vm("vm-2", "web-02", "Running")));
        var mixed = poll(onlyUpdates, holder, vmList(vm("vm-1", "web-01", "Halted"), vm("vm-2", "web-02", "Running"), vm("vm-3", "web-03", "Running")));

        assertThat(added.isPresent(), is(false));
        assertThat(summary(mixed), contains("UPDATE:vm-1"));
    }

    @Test
    void several_events_are_reported_together_in_one_execution() throws Exception {
        var trigger = trigger().build();
        var holder = context(trigger);
        poll(trigger, holder, vmList(vm("vm-1", "a", "Running"), vm("vm-2", "b", "Running")));

        var result = poll(trigger, holder, vmList(vm("vm-1", "a", "Halted"), vm("vm-3", "c", "Running")));

        assertThat(summary(result), contains("UPDATE:vm-1", "ADD:vm-3", "REMOVE:vm-2"));
    }

    @Test
    void the_name_regex_restricts_the_watched_vms_and_a_vm_leaving_it_is_a_removal() throws Exception {
        var trigger = trigger().nameRegex(prop("^web-")).build();
        var holder = context(trigger);
        poll(trigger, holder, vmList(vm("vm-1", "web-01", "Running"), vm("vm-2", "db-01", "Running")));

        var added = poll(trigger, holder, vmList(vm("vm-1", "web-01", "Running"), vm("vm-2", "db-01", "Halted"), vm("vm-3", "web-02", "Running")));
        var renamedOut = poll(trigger, holder, vmList(vm("vm-1", "old-01", "Running"), vm("vm-2", "db-01", "Halted"), vm("vm-3", "web-02", "Running")));

        assertThat(summary(added), contains("ADD:vm-3"));
        assertThat(summary(renamedOut), contains("REMOVE:vm-1"));
    }

    @Test
    void the_name_regex_fetches_the_name_even_when_it_is_not_a_watched_field() throws Exception {
        var trigger = trigger().fields(prop(List.of("power_state"))).nameRegex(prop("web")).build();

        poll(trigger, vmList(vm("vm-1", "web-01", "Running")));

        var query = URLDecoder.decode(stub.requests("GET", "/vms").getFirst().query(), StandardCharsets.UTF_8);
        assertThat(query, containsString("name_label"));
    }

    @Test
    void an_unsafe_name_regex_is_rejected_before_any_call() {
        var trigger = trigger().nameRegex(prop("(a+)+$")).build();

        var e = assertThrows(IllegalArgumentException.class, () -> poll(trigger, vmList()));

        assertThat(e.getMessage(), containsString("nameRegex"));
        assertThat(stub.requests("GET", "/vms"), empty());
    }

    @Test
    void emit_on_first_run_reports_the_existing_vms_as_added_once() throws Exception {
        var trigger = trigger().emitOnFirstRun(prop(true)).build();
        var holder = context(trigger);

        var first = poll(trigger, holder, vmList(vm("vm-1", "web-01", "Running"), vm("vm-2", "db-01", "Running")));
        var second = poll(trigger, holder, vmList(vm("vm-1", "web-01", "Running"), vm("vm-2", "db-01", "Running")));

        assertThat(summary(first), contains("ADD:vm-1", "ADD:vm-2"));
        assertThat(second.isPresent(), is(false));
    }

    @Test
    void changing_the_watched_fields_records_a_new_baseline_instead_of_firing() throws Exception {
        var initial = trigger().build();
        var holder = context(initial);
        poll(initial, holder, vmList(vm("vm-1", "web-01", "Running")));

        var edited = Trigger.builder().id(initial.getId()).type(Trigger.class.getName()).url(prop(stub.url())).token(prop(TOKEN))
            .fields(prop(List.of("name_label", "tags"))).build();
        var afterEdit = poll(edited, holder, vmList("{\"id\":\"vm-1\",\"name_label\":\"web-01\",\"tags\":[\"prod\"]}"));
        var changed = poll(edited, holder, vmList("{\"id\":\"vm-1\",\"name_label\":\"web-01\",\"tags\":[\"prod\",\"x\"]}"));

        assertThat(afterEdit.isPresent(), is(false));
        assertThat(summary(changed), contains("UPDATE:vm-1"));
    }

    private static KVStore kv(TriggerContextHolder holder) throws Exception {
        return holder.conditionContext().getRunContext().namespaceKv(holder.triggerContext().getNamespace());
    }

    // the namespace is shared by every test of this class: pick the key of this trigger
    private static String stateKey(TriggerContextHolder holder, KVStore kv) throws Exception {
        var triggerId = holder.triggerContext().getTriggerId();
        return kv.list().stream().map(KVEntry::key).filter(key -> key.endsWith("_" + triggerId.length() + "_" + triggerId)).findFirst().orElseThrow();
    }

    // the KV store does not refresh an entry's metadata on overwrite, so a marker added to the stored value shows whether a poll rewrote it
    @SuppressWarnings("unchecked")
    private static void mark(TriggerContextHolder holder) throws Exception {
        var kv = kv(holder);
        var key = stateKey(holder, kv);
        var state = new HashMap<>((Map<String, Object>) kv.getValue(key).orElseThrow().value());
        state.put("marker", true);
        kv.put(key, new KVValueAndMetadata(null, state));
    }

    private static boolean isMarked(TriggerContextHolder holder) throws Exception {
        var kv = kv(holder);
        return ((Map<?, ?>) kv.getValue(stateKey(holder, kv)).orElseThrow().value()).containsKey("marker");
    }

    @Test
    void an_unchanged_poll_does_not_rewrite_the_state_but_a_change_and_a_signature_change_do() throws Exception {
        var trigger = trigger().build();
        var holder = context(trigger);
        poll(trigger, holder, vmList(vm("vm-1", "web-01", "Running")));

        mark(holder);
        poll(trigger, holder, vmList(vm("vm-1", "web-01", "Running")));
        var markedAfterUnchanged = isMarked(holder);

        poll(trigger, holder, vmList(vm("vm-1", "web-01", "Halted")));
        var markedAfterChange = isMarked(holder);

        mark(holder);
        var edited = Trigger.builder().id(trigger.getId()).type(Trigger.class.getName()).url(prop(stub.url())).token(prop(TOKEN))
            .fields(prop(List.of("name_label"))).build();
        poll(edited, holder, vmList(vm("vm-1", "web-01", "Halted")));

        assertThat(markedAfterUnchanged, is(true));
        assertThat(markedAfterChange, is(false));
        assertThat(isMarked(holder), is(false));
    }

    @Test
    void a_change_hidden_by_the_event_type_filter_still_advances_the_stored_state() throws Exception {
        var trigger = trigger().eventType(prop(List.of(Trigger.EventType.ADD))).build();
        var holder = context(trigger);
        poll(trigger, holder, vmList(vm("vm-1", "web-01", "Running")));
        mark(holder);

        var hidden = poll(trigger, holder, vmList(vm("vm-1", "web-01", "Halted")));

        assertThat(hidden.isPresent(), is(false));
        assertThat(isMarked(holder), is(false));
    }

    @Test
    void a_failing_poll_keeps_the_previous_state() throws Exception {
        var trigger = trigger().build();
        var holder = context(trigger);
        poll(trigger, holder, vmList(vm("vm-1", "web-01", "Running")));

        var e = assertThrows(IllegalStateException.class, () -> poll(trigger, holder, Response.json(500, "{\"error\":\"down\"}")));
        var recovered = poll(trigger, holder, vmList(vm("vm-1", "web-01", "Halted")));

        assertThat(e.getMessage(), containsString("HTTP 500"));
        assertThat(summary(recovered), contains("UPDATE:vm-1"));
    }

    @Test
    void the_state_of_two_triggers_does_not_mix() throws Exception {
        var first = trigger().build();
        var second = trigger().build();
        var firstHolder = context(first);
        var secondHolder = context(second);
        poll(first, firstHolder, vmList(vm("vm-1", "web-01", "Running")));

        var secondFirstPoll = poll(second, secondHolder, vmList(vm("vm-1", "web-01", "Halted")));

        assertThat(secondFirstPoll.isPresent(), is(false));
    }

    @Test
    void the_request_carries_the_filter_and_the_fields_and_no_limit() throws Exception {
        var trigger = trigger().filter(prop("power_state:Running")).fields(prop(List.of("name_label,tags"))).build();

        poll(trigger, vmList());

        var query = URLDecoder.decode(stub.requests("GET", "/vms").getFirst().query(), StandardCharsets.UTF_8);
        assertThat(query, containsString("filter=power_state:Running"));
        assertThat(query, containsString("fields=name_label,tags,id"));
        assertThat(query, not(containsString("limit")));
    }

    @Test
    void numbers_read_back_from_the_state_do_not_look_like_changes() throws Exception {
        var trigger = trigger().fields(prop(List.of("CPUs", "memory"))).build();
        var holder = context(trigger);
        var same = vmList("{\"id\":\"vm-1\",\"CPUs\":{\"max\":2,\"number\":2},\"memory\":{\"size\":4294967296}}");
        poll(trigger, holder, same);

        assertThat(poll(trigger, holder, same).isPresent(), is(false));
    }

    @Test
    void diff_compares_the_watched_fields_regardless_of_key_order_and_number_type() {
        var before = Map.of("vm-1", (Map<String, Object>) Map.<String, Object>of("a", 1, "b", Map.of("x", 2L, "y", 3)));
        var after = Map.of("vm-1", (Map<String, Object>) Map.<String, Object>of("b", Map.of("y", 3L, "x", 2), "a", 1L));

        assertThat(VmWatch.diff(before, after), empty());
        assertThat(VmWatch.diff(before, Map.of()), hasSize(1));
    }

    private static String pooled(String id, String power) {
        return "{\"id\":\"" + id + "\",\"name_label\":\"" + id + "\",\"power_state\":\"" + power + "\",\"$pool\":\"pool-1\"}";
    }

    private void poolAnswers(int status) {
        stub.on("GET", "/pools/pool-1", Response.json(status, status == 200 ? "{\"id\":\"pool-1\"}" : "{\"error\":\"no\"}"));
    }

    private static TriggerContextHolder recording(TriggerContextHolder holder, List<String> logs) {
        var runContext = Mockito.spy(holder.conditionContext().getRunContext());
        Mockito.doReturn(recordingLogger(logs)).when(runContext).logger();
        return new TriggerContextHolder(holder.conditionContext().withRunContext(runContext), holder.triggerContext());
    }

    private static List<String> warnings(List<String> logs) {
        return logs.stream().filter(line -> line.startsWith("warn: ")).toList();
    }

    private static Map<?, ?> state(TriggerContextHolder holder) throws Exception {
        var kv = kv(holder);
        return (Map<?, ?>) kv.getValue(stateKey(holder, kv)).orElseThrow().value();
    }

    @Test
    void a_lost_pool_that_comes_back_reports_nothing_and_is_warned_about_once() throws Exception {
        var trigger = trigger().build();
        var logs = new CopyOnWriteArrayList<String>();
        var holder = recording(context(trigger), logs);
        var all = vmList(pooled("vm-1", "Running"), pooled("vm-2", "Running"));
        poll(trigger, holder, all);

        // nothing is stubbed for the pool yet: 404
        var lost = poll(trigger, holder, vmList());
        var stillLost = poll(trigger, holder, vmList());

        assertThat(lost.isPresent(), is(false));
        assertThat(stillLost.isPresent(), is(false));
        assertThat(stub.requests("GET", "/pools/pool-1"), hasSize(2));
        assertThat(warnings(logs), contains(containsString("pool pool-1 (disconnected or removed): 2 VM(s)")));
        assertThat(((Map<?, ?>) state(holder).get("vms")).keySet(), hasSize(2));

        poolAnswers(200);
        assertThat(poll(trigger, holder, all).isPresent(), is(false));
        assertThat((List<?>) state(holder).get("held"), empty());
    }

    @Test
    void a_vm_deleted_from_a_connected_pool_is_removed_without_its_pool_in_the_output() throws Exception {
        var trigger = trigger().build();
        var holder = context(trigger);
        poll(trigger, holder, vmList(pooled("vm-1", "Running"), pooled("vm-2", "Running")));
        poolAnswers(200);

        var result = poll(trigger, holder, vmList(pooled("vm-1", "Running")));

        assertThat(summary(result), contains("REMOVE:vm-2"));
        assertThat(changes(result).getFirst().get("vm"), is(Map.of("id", "vm-2", "name_label", "vm-2", "power_state", "Running")));
        assertThat(URLDecoder.decode(stub.requests("GET", "/vms").getFirst().query(), StandardCharsets.UTF_8), containsString("$pool"));
    }

    @Test
    void a_vm_deleted_while_its_pool_was_lost_is_removed_once_the_pool_is_back() throws Exception {
        var trigger = trigger().build();
        var holder = context(trigger);
        poll(trigger, holder, vmList(pooled("vm-1", "Running"), pooled("vm-2", "Running")));
        assertThat(poll(trigger, holder, vmList()).isPresent(), is(false));
        poolAnswers(200);

        var result = poll(trigger, holder, vmList(pooled("vm-1", "Halted")));

        assertThat(summary(result), contains("UPDATE:vm-1", "REMOVE:vm-2"));
    }

    @Test
    void a_pool_that_cannot_be_read_does_not_hold_its_removed_vms() throws Exception {
        var trigger = trigger().build();
        var holder = context(trigger);
        poll(trigger, holder, vmList(pooled("vm-1", "Running")));
        poolAnswers(403);

        assertThat(summary(poll(trigger, holder, vmList())), contains("REMOVE:vm-1"));
    }

    @Test
    void a_vm_back_between_the_listing_and_the_pool_check_is_not_removed() throws Exception {
        var trigger = trigger().build();
        var holder = context(trigger);
        poll(trigger, holder, vmList(pooled("vm-1", "Running")));
        var listings = new AtomicInteger();
        stub.on("GET", "/vms", request -> listings.incrementAndGet() == 1 ? vmList() : vmList(pooled("vm-1", "Halted")));
        poolAnswers(200);

        var result = trigger.eval(holder.conditionContext(), holder.triggerContext());

        assertThat(summary(result), contains("UPDATE:vm-1"));
    }

    @Test
    void a_vm_that_left_the_name_pattern_is_removed_without_asking_about_its_pool() throws Exception {
        var trigger = trigger().nameRegex(prop("^vm-")).build();
        var holder = context(trigger);
        poll(trigger, holder, vmList(pooled("vm-1", "Running")));

        var result = poll(trigger, holder, vmList("{\"id\":\"vm-1\",\"name_label\":\"old\",\"$pool\":\"pool-1\"}"));

        assertThat(summary(result), contains("REMOVE:vm-1"));
        assertThat(stub.requests("GET", "/pools/pool-1"), empty());
    }

    @Test
    void a_failing_pool_check_loses_nothing() throws Exception {
        var trigger = trigger().build();
        var holder = context(trigger);
        poll(trigger, holder, vmList(pooled("vm-1", "Running"), pooled("vm-2", "Running")));
        poolAnswers(500);

        var e = assertThrows(IllegalStateException.class, () -> poll(trigger, holder, vmList(pooled("vm-1", "Halted"))));
        poolAnswers(200);
        var recovered = poll(trigger, holder, vmList(pooled("vm-1", "Halted")));

        assertThat(e.getMessage(), containsString("HTTP 500"));
        assertThat(summary(recovered), contains("UPDATE:vm-1", "REMOVE:vm-2"));
    }

    @Test
    void a_state_without_pools_keeps_its_baseline_and_an_unchanged_poll_adds_them() throws Exception {
        var trigger = trigger().build();
        var holder = context(trigger);
        poll(trigger, holder, vmList(pooled("vm-1", "Running"), pooled("vm-2", "Running")));
        var kv = kv(holder);
        var key = stateKey(holder, kv);
        var old = new HashMap<>(state(holder));
        old.remove("pools");
        old.remove("held");
        kv.put(key, new KVValueAndMetadata(null, old));

        var unchanged = poll(trigger, holder, vmList(pooled("vm-1", "Running"), pooled("vm-2", "Running")));

        assertThat(unchanged.isPresent(), is(false));
        assertThat(state(holder).get("pools"), is(Map.of("vm-1", "pool-1", "vm-2", "pool-1")));
    }

    @Test
    void a_vm_of_a_state_without_pools_is_removed_as_before() throws Exception {
        var trigger = trigger().build();
        var holder = context(trigger);
        poll(trigger, holder, vmList(vm("vm-1", "web-01", "Running")));
        var kv = kv(holder);
        var key = stateKey(holder, kv);
        var old = new HashMap<>(state(holder));
        old.remove("pools");
        old.remove("held");
        kv.put(key, new KVValueAndMetadata(null, old));

        assertThat(summary(poll(trigger, holder, vmList())), contains("REMOVE:vm-1"));
    }
}
