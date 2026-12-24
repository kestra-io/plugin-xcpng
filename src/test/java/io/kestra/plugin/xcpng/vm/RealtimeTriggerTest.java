package io.kestra.plugin.xcpng.vm;

import io.kestra.core.models.triggers.TriggerEvaluationResult;
import io.kestra.core.storages.kv.KVValueAndMetadata;
import io.kestra.core.scheduler.model.TriggerState;
import io.kestra.core.models.property.Property;
import com.fasterxml.jackson.core.type.TypeReference;
import io.kestra.core.models.conditions.ConditionContext;
import io.kestra.core.serializers.JacksonMapper;
import io.kestra.core.utils.TestsUtils;
import io.kestra.plugin.xcpng.AbstractXoStubTest;
import io.kestra.plugin.xcpng.Eventually;
import io.kestra.plugin.xcpng.XoEventsStub;
import io.kestra.plugin.xcpng.XoStubServer.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThan;
import static org.hamcrest.Matchers.not;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;

class RealtimeTriggerTest extends AbstractXoStubTest {
    private static final Duration WAIT = Duration.ofSeconds(15);

    private final AtomicReference<Response> vms = new AtomicReference<>(Response.json(200, "[]"));
    private final List<TriggerEvaluationResult> results = new CopyOnWriteArrayList<>();
    private final List<Throwable> errors = new CopyOnWriteArrayList<>();
    private final AtomicBoolean completed = new AtomicBoolean();
    private final List<String> logs = new CopyOnWriteArrayList<>();
    private XoEventsStub events;
    private RealtimeTrigger running;
    private Thread listener;

    @AfterEach
    void stopTrigger() throws InterruptedException {
        if (running != null) {
            running.kill();
        }
        if (listener != null) {
            listener.join(Duration.ofSeconds(20));
        }
    }

    private static String vm(String id, String name, String power) {
        return "{\"id\":\"" + id + "\",\"name_label\":\"" + name + "\",\"power_state\":\"" + power + "\"}";
    }

    private static Response vmList(String... vms) {
        return Response.json(200, "[" + String.join(",", vms) + "]");
    }

    private RealtimeTrigger.RealtimeTriggerBuilder<?, ?> trigger() {
        return trigger(true);
    }

    // the heartbeat lets the stub notice a client that left, but it also keeps the stream alive: off, the stream goes quiet
    private RealtimeTrigger.RealtimeTriggerBuilder<?, ?> trigger(boolean heartbeat) {
        stub.on("GET", "/vms", request -> vms.get());
        events = heartbeat ? XoEventsStub.on(stub).heartbeat() : XoEventsStub.on(stub);
        return RealtimeTrigger.builder().id(id()).type(RealtimeTrigger.class.getName()).url(prop(stub.url())).token(prop(TOKEN));
    }

    private void start(RealtimeTrigger trigger) throws Exception {
        start(trigger, TestsUtils.mockTrigger(runContextFactory, trigger));
    }

    private void start(RealtimeTrigger trigger, Map.Entry<ConditionContext, TriggerState> mock) throws Exception {
        running = trigger;
        var runContext = spy(mock.getKey().getRunContext());
        doReturn(recordingLogger(logs)).when(runContext).logger();
        var publisher = trigger.eval(mock.getKey().withRunContext(runContext), mock.getValue().context());
        // the publisher blocks the subscribing thread for as long as the trigger lives
        listener = Thread.ofPlatform().name("test-listener").start(() -> Flux.from(publisher).subscribe(results::add, errors::add, () -> completed.set(true)));
    }

    // the subscription is made before the VMs are listed: once both happened, the trigger is listening
    private XoEventsStub.Connection startAndAwaitReady(RealtimeTrigger trigger, int connectionIndex, int vmListings) throws Exception {
        if (running == null) {
            start(trigger);
        }
        var connection = events.connection(connectionIndex, WAIT);
        Eventually.await("the subscription and the VM listing", WAIT, () -> !stub.requests("POST", "/events/" + connection.id() + "/subscriptions").isEmpty()
            && stub.requests("GET", "/vms").size() >= vmListings);
        settle();
        return connection;
    }

    // past the window in which an event is checked with XO because it may be older than the VM listing
    private static void settle() throws InterruptedException {
        Thread.sleep(VmWatch.SETTLE.toMillis() + 100);
    }

    private XoEventsStub.Connection ready(RealtimeTrigger trigger) throws Exception {
        return startAndAwaitReady(trigger, 0, 1);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> variables(TriggerEvaluationResult result) {
        return (Map<String, Object>) (Map<?, ?>) result.trigger().getVariables();
    }

    private List<String> summary() {
        return results.stream().map(result -> variables(result).get("eventType") + ":" + variables(result).get("id")).toList();
    }

    private void awaitResults(int count) throws InterruptedException {
        Eventually.await(count + " execution(s)", WAIT, () -> results.size() >= count);
    }

    @Test
    void it_records_a_silent_baseline_then_fires_once_per_add_update_and_remove() throws Exception {
        vms.set(vmList(vm("vm-1", "web-01", "Running")));
        var trigger = trigger().build();
        var connection = ready(trigger);

        assertThat(results, empty());
        connection.send("add", vm("vm-2", "web-02", "Running"));
        connection.send("update", vm("vm-1", "web-01", "Halted"));
        connection.send("remove", vm("vm-2", "web-02", "Running"));
        awaitResults(3);

        assertThat(summary(), contains("ADD:vm-2", "UPDATE:vm-1", "REMOVE:vm-2"));
        assertThat(variables(results.getFirst()).get("vm"), is(Map.of("id", "vm-2", "name_label", "web-02", "power_state", "Running")));
        assertThat(((Map<?, ?>) variables(results.get(1)).get("vm")).get("power_state"), is("Halted"));
        assertThat(((Map<?, ?>) variables(results.get(2)).get("vm")).get("name_label"), is("web-02"));
        assertThat(errors, empty());
    }

    @Test
    void the_subscription_asks_xo_for_the_vm_collection_and_the_watched_fields() throws Exception {
        var trigger = trigger().fields(prop(List.of("power_state", "tags"))).nameRegex(prop("^web-")).build();
        var connection = ready(trigger);

        var body = JacksonMapper.toMap(stub.requests("POST", "/events/" + connection.id() + "/subscriptions").getFirst().body());

        assertThat(body, is(Map.of("collection", "VM", "fields", List.of("power_state", "tags", "id", "name_label", "$pool", "type"))));
    }

    // what XO 6.11 sends for `create_vm`: nothing but an `add` and a `remove` on VM-template, then an `update` on VM
    private static void sendCreateVm(XoEventsStub.Connection connection) {
        var template = "{\"$subscription\":\"VM-template\",\"id\":\"vm-9\",\"name_label\":\"web-09\",\"power_state\":\"Halted\",\"type\":\"VM-template\"}";
        connection.send("add", template);
        connection.send("remove", template);
        connection.send("update", xoVm("Halted"));
    }

    private static String xoVm(String power) {
        return "{\"$subscription\":\"VM\",\"id\":\"vm-9\",\"name_label\":\"web-09\",\"power_state\":\"" + power + "\",\"type\":\"VM\"}";
    }

    @Test
    void a_vm_made_by_create_vm_is_added_once_and_its_first_change_is_an_update() throws Exception {
        var trigger = trigger().build();
        var connection = ready(trigger);

        sendCreateVm(connection);
        connection.send("update", xoVm("Running"));
        awaitResults(2);
        Thread.sleep(300);

        assertThat(summary(), contains("ADD:vm-9", "UPDATE:vm-9"));
        assertThat(variables(results.getFirst()).get("vm"), is(Map.of("id", "vm-9", "name_label", "web-09", "power_state", "Halted")));
        var subscription = stub.requests("POST", "/events/" + connection.id() + "/subscriptions").getFirst();
        assertThat((List<Object>) JacksonMapper.toMap(subscription.body()).get("fields"), hasItem("type"));
    }

    @Test
    void a_refused_token_that_is_fixed_in_the_kv_store_is_used_by_the_next_attempt() throws Exception {
        stub.on("GET", "/events", Response.json(401, "{\"error\":\"unauthorized\"}"));
        var trigger = RealtimeTrigger.builder().id(id()).type(RealtimeTrigger.class.getName())
            .url(prop(stub.url())).token(parsed("{{ kv('XO_TOKEN') }}")).build();
        trigger.timings(t -> t.withRetryDelay(Duration.ofMillis(200)));
        var mock = TestsUtils.mockTrigger(runContextFactory, trigger);
        var kv = mock.getKey().getRunContext().namespaceKv(mock.getValue().context().getNamespace());
        kv.put("XO_TOKEN", new KVValueAndMetadata(null, "revoked-token"));

        start(trigger, mock);
        Eventually.await("the refused attempt", WAIT, () -> sentToken("revoked-token"));
        kv.put("XO_TOKEN", new KVValueAndMetadata(null, "new-token"));

        Eventually.await("an attempt with the new token", WAIT, () -> sentToken("new-token"));
        assertThat(logs("error").getFirst(), not(containsString("..")));
    }

    @Test
    void a_name_pattern_that_is_fixed_in_the_kv_store_is_used_by_the_next_attempt() throws Exception {
        var trigger = trigger().nameRegex(parsed("{{ kv('NAME_PATTERN') }}")).build();
        trigger.timings(t -> t.withRetryDelay(Duration.ofMillis(200)));
        var mock = TestsUtils.mockTrigger(runContextFactory, trigger);
        var kv = mock.getKey().getRunContext().namespaceKv(mock.getValue().context().getNamespace());
        kv.put("NAME_PATTERN", new KVValueAndMetadata(null, "(a+)+$"));

        start(trigger, mock);
        Eventually.await("the refused pattern", WAIT, () -> !logs("error").isEmpty());
        kv.put("NAME_PATTERN", new KVValueAndMetadata(null, "^web-"));

        Eventually.await("the baseline", WAIT, () -> logs("info").stream().anyMatch(line -> line.contains("Watching 0 VM(s)")));
    }

    // as read from a flow: unlike `Property.ofExpression`, such a property keeps its first rendered value
    private static Property<String> parsed(String expression) {
        return JacksonMapper.ofJson().convertValue(expression, new TypeReference<>() {
        });
    }

    private boolean sentToken(String token) {
        return stub.requests("GET", "/events").stream().anyMatch(request -> request.header("Cookie").contains(token));
    }

    @Test
    void the_event_type_filter_limits_what_fires_but_the_state_still_advances() throws Exception {
        var trigger = trigger().eventType(prop(List.of(Trigger.EventType.UPDATE))).build();
        var connection = ready(trigger);

        connection.send("add", vm("vm-2", "web-02", "Running"));
        connection.send("update", vm("vm-2", "web-02", "Halted"));
        connection.send("remove", vm("vm-2", "web-02", "Halted"));
        awaitResults(1);
        Thread.sleep(300);

        assertThat(summary(), contains("UPDATE:vm-2"));
    }

    @Test
    void the_name_pattern_keeps_the_other_vms_out_and_a_rename_out_of_it_is_a_removal() throws Exception {
        vms.set(vmList(vm("vm-1", "web-01", "Running")));
        var trigger = trigger().nameRegex(prop("^web-")).build();
        var connection = ready(trigger);

        connection.send("add", vm("vm-2", "db-01", "Running"));
        connection.send("update", vm("vm-1", "api-01", "Running"));
        awaitResults(1);
        Thread.sleep(300);

        assertThat(summary(), contains("REMOVE:vm-1"));
    }

    @Test
    void with_a_filter_each_event_is_checked_with_xo_and_only_matching_vms_fire() throws Exception {
        stub.on("GET", "/vms", request -> {
            var query = URLDecoder.decode(request.query(), StandardCharsets.UTF_8);
            return query.contains("id:vm-2") ? vmList(vm("vm-2", "web-02", "Running")) : vmList();
        });
        events = XoEventsStub.on(stub).heartbeat();
        var trigger = RealtimeTrigger.builder().id(id()).type(RealtimeTrigger.class.getName()).url(prop(stub.url())).token(prop(TOKEN))
            .filter(prop("tags:prod")).build();
        var connection = ready(trigger);

        connection.send("add", vm("vm-3", "web-03", "Running"));
        connection.send("add", vm("vm-2", "web-02", "Running"));
        awaitResults(1);
        Thread.sleep(300);

        assertThat(summary(), contains("ADD:vm-2"));
        var queries = stub.requests("GET", "/vms").stream().map(request -> URLDecoder.decode(request.query(), StandardCharsets.UTF_8)).toList();
        assertThat(queries.getFirst(), containsString("filter=tags:prod"));
        assertThat(queries.get(1), containsString("filter=(tags:prod) id:vm-3"));
    }

    @Test
    void a_malformed_event_is_skipped_and_the_trigger_keeps_listening() throws Exception {
        var trigger = trigger().build();
        var connection = ready(trigger);

        connection.send("update", "{not json");
        connection.send("add", vm("vm-2", "web-02", "Running"));
        awaitResults(1);

        assertThat(summary(), contains("ADD:vm-2"));
        assertThat(errors, empty());
    }

    @Test
    void a_silent_connection_is_reopened_subscribed_again_and_what_was_missed_is_reported_once() throws Exception {
        vms.set(vmList(vm("vm-1", "web-01", "Running")));
        // no heartbeat: the first connection goes quiet, which is what a proxy cutting the stream looks like
        var trigger = trigger(false).pingTimeout(prop(Duration.ofSeconds(3))).build();
        trigger.timings(t -> t.withPingTimeoutFloor(Duration.ZERO));
        var first = ready(trigger);
        assertThat(first.id(), is("conn-1"));

        vms.set(vmList(vm("vm-1", "web-01", "Halted"), vm("vm-2", "web-02", "Running")));
        var second = startAndAwaitReady(trigger, 1, 2);
        awaitResults(2);
        settle();
        // XO replays what it saw on the new connection: it is no news
        second.send("add", vm("vm-2", "web-02", "Running"));
        second.send("update", vm("vm-1", "web-01", "Halted"));
        second.send("update", vm("vm-1", "web-01", "Running"));
        awaitResults(3);
        Thread.sleep(300);

        assertThat(summary(), contains("UPDATE:vm-1", "ADD:vm-2", "UPDATE:vm-1"));
        assertThat(((Map<?, ?>) variables(results.getLast()).get("vm")).get("power_state"), is("Running"));
        assertThat(stub.requests("POST", "/events/conn-2/subscriptions"), hasSize(1));
        assertThat(errors, empty());
    }

    @Test
    void a_stream_ended_by_xo_is_reopened_and_the_trigger_resyncs() throws Exception {
        vms.set(vmList(vm("vm-1", "web-01", "Running"), vm("vm-2", "web-02", "Running")));
        var trigger = trigger().build();
        var first = ready(trigger);

        vms.set(vmList(vm("vm-1", "web-01", "Running")));
        first.drop();
        startAndAwaitReady(trigger, 1, 2);
        awaitResults(1);

        assertThat(summary(), contains("REMOVE:vm-2"));
        assertThat(stub.requests("POST", "/events/conn-2/subscriptions"), hasSize(1));
    }

    @Test
    void events_queued_before_the_resync_listing_never_report_an_older_state() throws Exception {
        vms.set(vmList(vm("vm-1", "web-01", "Halted")));
        var trigger = trigger().build();
        var first = ready(trigger);
        // XO queues the two changes on the new subscription, then answers the listing with the last state
        stub.on("GET", "/vms", request -> {
            if (events.connections().size() > 1) {
                var second = events.connections().get(1);
                second.send("update", vm("vm-1", "web-01", "Paused"));
                second.send("update", vm("vm-1", "web-01", "Running"));
                try {
                    Thread.sleep(400);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return vmList(vm("vm-1", "web-01", "Running"));
        });

        first.drop();
        events.connection(1, WAIT);
        awaitResults(1);
        Thread.sleep(1000);

        assertThat(summary(), contains("UPDATE:vm-1"));
        assertThat(((Map<?, ?>) variables(results.getFirst()).get("vm")).get("power_state"), is("Running"));
        assertThat(errors, empty());
    }

    @Test
    void stopping_unsubscribes_closes_the_stream_and_ends_the_publisher() throws Exception {
        var trigger = trigger().build();
        var connection = ready(trigger);

        trigger.stop();

        Eventually.await("the publisher to complete", WAIT, completed::get);
        assertThat(stub.requests("DELETE", "/events/conn-1/subscriptions/VM"), hasSize(1));
        Eventually.await("the stream to be closed", WAIT, connection::clientGone);
        Eventually.await("the reader thread to end", WAIT, () -> Thread.getAllStackTraces().keySet().stream().noneMatch(thread -> thread.getName().equals("xcpng-events-reader")));
        assertThat(errors, empty());
        // no reconnection after a stop
        Thread.sleep(1500);
        assertThat(events.connections(), hasSize(1));
    }

    @Test
    void killing_waits_until_the_stream_is_closed() throws Exception {
        var trigger = trigger().build();
        ready(trigger);

        trigger.kill();

        assertThat(completed.get(), is(true));
        assertThat(stub.requests("DELETE", "/events/conn-1/subscriptions/VM"), hasSize(1));
    }

    private RealtimeTrigger unstubbedStream() {
        stub.on("GET", "/vms", request -> vms.get());
        return RealtimeTrigger.builder().id(id()).type(RealtimeTrigger.class.getName()).url(prop(stub.url())).token(prop(TOKEN)).build();
    }

    private List<String> logs(String level) {
        return logs.stream().filter(line -> line.startsWith(level + ": ")).toList();
    }

    private void assertStillRunning() {
        assertThat(errors, empty());
        assertThat(completed.get(), is(false));
    }

    @Test
    void refused_credentials_are_logged_once_and_not_retried_at_once() throws Exception {
        stub.on("GET", "/events", Response.json(401, "{\"error\":\"unauthorized\"}"));

        start(unstubbedStream());
        Eventually.await("the failure to be logged", WAIT, () -> !logs("error").isEmpty());
        Thread.sleep(2500);

        assertStillRunning();
        assertThat(stub.requests("GET", "/events"), hasSize(1));
        assertThat(logs("error"), hasSize(1));
        assertThat(logs("error").getFirst(), containsString("HTTP 401"));
        assertThat(logs("error").getFirst(), containsString("PT1M"));
    }

    @Test
    void a_repeated_refusal_is_logged_at_error_once_and_the_trigger_fires_once_xo_accepts_it() throws Exception {
        stub.on("GET", "/events", Response.json(403, "{\"error\":\"forbidden\"}"));
        var trigger = unstubbedStream();
        trigger.timings(t -> t.withRetryDelay(Duration.ofMillis(200)));

        start(trigger);
        Eventually.await("several attempts", WAIT, () -> stub.requests("GET", "/events").size() >= 3);

        assertStillRunning();
        assertThat(logs("error"), hasSize(1));
        assertThat(logs("error").getFirst(), containsString("ACLs"));
        assertThat(logs("debug").stream().filter(line -> line.contains("still cannot run")).toList(), not(empty()));

        events = XoEventsStub.on(stub).heartbeat();
        var connection = startAndAwaitReady(trigger, 0, 1);
        connection.send("add", vm("vm-2", "web-02", "Running"));
        awaitResults(1);

        assertThat(summary(), contains("ADD:vm-2"));
        assertThat(logs("error"), hasSize(1));
        assertStillRunning();
    }

    @Test
    void a_refused_first_listing_is_retried_and_the_trigger_recovers() throws Exception {
        var trigger = trigger().build();
        trigger.timings(t -> t.withRetryDelay(Duration.ofMillis(200)));
        vms.set(Response.json(403, "{\"error\":\"forbidden\"}"));

        start(trigger);
        Eventually.await("several listings", WAIT, () -> stub.requests("GET", "/vms").size() >= 2);
        assertStillRunning();
        assertThat(logs("error"), hasSize(1));

        vms.set(vmList(vm("vm-1", "web-01", "Running")));
        Eventually.await("the baseline", WAIT, () -> logs("info").stream().anyMatch(line -> line.contains("Watching 1 VM(s)")));
        settle();
        events.connections().getLast().send("add", vm("vm-2", "web-02", "Running"));
        awaitResults(1);

        assertThat(summary(), contains("ADD:vm-2"));
    }

    @Test
    void a_different_failure_is_logged_again() throws Exception {
        stub.on("GET", "/events", Response.json(403, "{\"error\":\"forbidden\"}"));
        var trigger = unstubbedStream();
        trigger.timings(t -> t.withRetryDelay(Duration.ofMillis(200)));

        start(trigger);
        Eventually.await("the first failure", WAIT, () -> logs("error").size() == 1);
        stub.on("GET", "/events", Response.json(401, "{\"error\":\"unauthorized\"}"));
        Eventually.await("the second failure", WAIT, () -> logs("error").size() == 2);

        assertThat(logs("error").getLast(), containsString("HTTP 401"));
    }

    @Test
    void stopping_during_the_long_wait_after_a_refusal_ends_the_publisher_promptly() throws Exception {
        stub.on("GET", "/events", Response.json(403, "{\"error\":\"forbidden\"}"));
        start(unstubbedStream());
        Eventually.await("the failure to be logged", WAIT, () -> !logs("error").isEmpty());

        running.stop();

        Eventually.await("the publisher to complete", Duration.ofSeconds(3), completed::get);
        assertThat(errors, empty());
    }

    @Test
    void killing_during_the_long_wait_after_a_refusal_returns_promptly() throws Exception {
        stub.on("GET", "/events", Response.json(403, "{\"error\":\"forbidden\"}"));
        start(unstubbedStream());
        Eventually.await("the failure to be logged", WAIT, () -> !logs("error").isEmpty());

        var before = System.nanoTime();
        running.kill();

        assertThat(Duration.ofNanos(System.nanoTime() - before), lessThan(Duration.ofSeconds(3)));
        Eventually.await("the publisher to complete", Duration.ofSeconds(3), completed::get);
        assertThat(errors, empty());
    }

    @Test
    void a_ping_timeout_that_is_not_positive_is_logged_without_calling_xo() throws Exception {
        start(trigger().pingTimeout(prop(Duration.ZERO)).build());
        Eventually.await("the failure to be logged", WAIT, () -> !logs("error").isEmpty());

        assertStillRunning();
        assertThat(logs("error").getFirst(), containsString("'pingTimeout' must be longer than PT30S"));
        assertThat(stub.requests(), empty());
    }

    @Test
    void a_ping_timeout_of_the_ping_interval_is_refused() throws Exception {
        start(trigger().pingTimeout(prop(Duration.ofSeconds(30))).build());
        Eventually.await("the failure to be logged", WAIT, () -> !logs("error").isEmpty());

        assertStillRunning();
        assertThat(logs("error").getFirst(), containsString("'pingTimeout' must be longer than PT30S but was PT30S"));
        assertThat(stub.requests(), empty());
    }

    @Test
    void a_ping_timeout_just_over_the_ping_interval_is_accepted() throws Exception {
        ready(trigger().pingTimeout(prop(Duration.ofSeconds(31))).build());

        assertThat(logs("error"), empty());
    }

    private static String taggedVm(String power) {
        return "{\"id\":\"vm-1\",\"name_label\":\"web-01\",\"power_state\":\"" + power + "\"}";
    }

    private long listingsOfAllVms() {
        return stub.requests("GET", "/vms").stream()
            .map(request -> URLDecoder.decode(request.query(), StandardCharsets.UTF_8))
            .filter(query -> !query.contains("id:"))
            .count();
    }

    @Test
    void a_vm_that_starts_matching_through_an_unwatched_field_is_listed_again_and_its_next_change_is_an_update() throws Exception {
        var trigger = trigger().filter(prop("tags:prod")).eventType(prop(List.of(Trigger.EventType.UPDATE))).build();
        trigger.timings(t -> t.withResyncInterval(Duration.ofMillis(300)));
        var connection = ready(trigger);

        // tagged: XO sends no event, `tags` is not subscribed to
        vms.set(vmList(taggedVm("Running")));
        Eventually.await("the VM to be listed", WAIT, () -> logs("info").stream().anyMatch(line -> line.contains("found 1 change(s)")));
        settle();
        vms.set(vmList(taggedVm("Halted")));
        connection.send("update", taggedVm("Halted"));
        awaitResults(1);
        Thread.sleep(800);

        assertThat(summary(), contains("UPDATE:vm-1"));
        assertThat(events.connections(), hasSize(1));
    }

    @Test
    void a_vm_that_stops_matching_through_an_unwatched_field_is_removed_without_any_event_or_reconnect() throws Exception {
        vms.set(vmList(taggedVm("Running")));
        var trigger = trigger().filter(prop("tags:prod")).build();
        trigger.timings(t -> t.withResyncInterval(Duration.ofMillis(300)));
        ready(trigger);

        vms.set(vmList());
        awaitResults(1);
        Thread.sleep(800);

        assertThat(summary(), contains("REMOVE:vm-1"));
        assertThat(events.connections(), hasSize(1));
        assertThat(logs("debug"), hasItem("debug: Periodic listing of the VMs: no change"));
    }

    @Test
    void a_busy_stream_does_not_hold_the_periodic_listing_back() throws Exception {
        vms.set(vmList(taggedVm("Running")));
        var trigger = trigger().filter(prop("tags:prod")).build();
        trigger.timings(t -> t.withResyncInterval(Duration.ofMillis(500)));
        var connection = ready(trigger);
        var before = listingsOfAllVms();

        // events closer together than the wait for the next one, so the stream is never idle
        var deadline = System.nanoTime() + Duration.ofSeconds(3).toNanos();
        while (System.nanoTime() < deadline) {
            connection.send("update", taggedVm("Running"));
            Thread.sleep(50);
        }

        assertThat(listingsOfAllVms(), greaterThan(before + 1));
    }

    @Test
    void without_a_filter_the_vms_are_not_listed_periodically() throws Exception {
        var trigger = trigger().build();
        trigger.timings(t -> t.withResyncInterval(Duration.ofMillis(100)));
        ready(trigger);

        Thread.sleep(1500);

        assertThat(stub.requests("GET", "/vms"), hasSize(1));
    }

    @Test
    void only_a_connection_that_was_synced_long_enough_starts_the_backoff_over() throws Exception {
        var trigger = unstubbedStream();
        trigger.timings(t -> t.withStableAfter(Duration.ofSeconds(1)));
        // two attempts that last longer than `stableAfter` but never get to be subscribed
        stub.on("GET", "/events", request -> {
            try {
                Thread.sleep(1200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return Response.json(503, "{\"error\":\"starting\"}");
        });

        start(trigger);
        Eventually.await("two failed attempts", WAIT, () -> logs("warn").size() >= 2);
        events = XoEventsStub.on(stub).heartbeat();
        assertThat(logs("warn").get(0), containsString("Reconnecting in PT1S"));
        assertThat(logs("warn").get(1), containsString("Reconnecting in PT2S"));

        var connection = startAndAwaitReady(trigger, 0, 1);
        connection.drop();
        Eventually.await("the drop", WAIT, () -> logs("warn").size() >= 3);

        assertThat(logs("warn").get(2), containsString("Reconnecting in PT1S"));
    }

    @Test
    void an_unsafe_name_pattern_is_logged_without_calling_xo() throws Exception {
        start(trigger().nameRegex(prop("(a+)+$")).build());
        Eventually.await("the failure to be logged", WAIT, () -> !logs("error").isEmpty());

        assertStillRunning();
        assertThat(logs("error").getFirst(), containsString("Invalid 'nameRegex'"));
        assertThat(stub.requests(), empty());
    }

    private static String pooled(String id, String power) {
        return "{\"id\":\"" + id + "\",\"name_label\":\"" + id + "\",\"power_state\":\"" + power + "\",\"$pool\":\"pool-1\"}";
    }

    private void poolAnswers(int status) {
        stub.on("GET", "/pools/pool-1", Response.json(status, status == 200 ? "{\"id\":\"pool-1\"}" : "{\"error\":\"no\"}"));
    }

    private List<String> poolWarnings() {
        return logs("warn").stream().filter(line -> line.contains("no longer has pool pool-1")).toList();
    }

    private void loseThePool(XoEventsStub.Connection connection, String... ids) {
        vms.set(vmList());
        for (var id : ids) {
            connection.send("remove", pooled(id, "Running"));
        }
    }

    @Test
    void the_remove_events_of_a_lost_pool_report_nothing_and_cost_one_pool_check() throws Exception {
        vms.set(vmList(pooled("vm-1", "Running"), pooled("vm-2", "Running"), pooled("vm-3", "Running")));
        var trigger = trigger().build();
        var connection = ready(trigger);

        // nothing is stubbed for the pool: 404
        loseThePool(connection, "vm-1", "vm-2", "vm-3");
        Eventually.await("the pool to be reported lost", WAIT, () -> !poolWarnings().isEmpty());
        Thread.sleep(500);
        // XO reconnects: it announces the VMs again
        poolAnswers(200);
        connection.send("add", pooled("vm-1", "Running"));
        connection.send("add", pooled("vm-2", "Running"));
        connection.send("add", pooled("vm-3", "Halted"));
        awaitResults(1);
        Thread.sleep(300);

        assertThat(summary(), contains("UPDATE:vm-3"));
        assertThat(variables(results.getFirst()).get("vm"), is(Map.of("id", "vm-3", "name_label", "vm-3", "power_state", "Halted")));
        assertThat(poolWarnings(), contains(containsString("3 VM(s)")));
        assertThat(stub.requests("GET", "/pools/pool-1"), hasSize(1));
        assertThat(stub.requests("GET", "/vms"), hasSize(1));
    }

    @Test
    void a_vm_deleted_while_its_pool_was_lost_is_removed_by_a_listing_once_the_pool_is_back() throws Exception {
        vms.set(vmList(pooled("vm-1", "Running"), pooled("vm-2", "Running")));
        var trigger = trigger().build();
        trigger.timings(t -> t.withResyncInterval(Duration.ofMillis(300)));
        var connection = ready(trigger);

        loseThePool(connection, "vm-1", "vm-2");
        Eventually.await("the pool to be reported lost", WAIT, () -> !poolWarnings().isEmpty());
        Thread.sleep(800);
        assertThat(results, empty());
        // vm-2 was deleted while the pool was away, and XO sends no event for it
        vms.set(vmList(pooled("vm-1", "Running")));
        poolAnswers(200);
        awaitResults(1);
        Thread.sleep(300);
        var listings = stub.requests("GET", "/vms").size();
        Thread.sleep(800);

        assertThat(summary(), contains("REMOVE:vm-2"));
        assertThat(poolWarnings(), hasSize(1));
        // nothing is held anymore: no more periodic listing
        assertThat(stub.requests("GET", "/vms"), hasSize(listings));
    }

    @Test
    void a_remove_event_of_a_connected_pool_is_a_removal() throws Exception {
        vms.set(vmList(pooled("vm-1", "Running")));
        var trigger = trigger().build();
        var connection = ready(trigger);
        poolAnswers(200);

        loseThePool(connection, "vm-1");
        awaitResults(1);

        assertThat(summary(), contains("REMOVE:vm-1"));
        assertThat(variables(results.getFirst()).get("vm"), is(Map.of("id", "vm-1", "name_label", "vm-1", "power_state", "Running")));
    }

    @Test
    void a_remove_event_with_a_pool_that_cannot_be_read_is_a_removal() throws Exception {
        vms.set(vmList(pooled("vm-1", "Running")));
        var trigger = trigger().build();
        var connection = ready(trigger);
        poolAnswers(403);

        loseThePool(connection, "vm-1");
        awaitResults(1);

        assertThat(summary(), contains("REMOVE:vm-1"));
    }

    @Test
    void a_failing_pool_check_reconnects_and_loses_nothing() throws Exception {
        vms.set(vmList(pooled("vm-1", "Running")));
        var trigger = trigger().build();
        var connection = ready(trigger);
        poolAnswers(500);

        loseThePool(connection, "vm-1");
        Eventually.await("the failed check", WAIT, () -> logs("warn").stream().anyMatch(line -> line.contains("Cannot check whether")));
        assertThat(results, empty());
        poolAnswers(200);
        awaitResults(1);
        Thread.sleep(300);

        assertThat(summary(), contains("REMOVE:vm-1"));
        assertStillRunning();
    }

    @Test
    void with_a_filter_a_lookup_that_finds_nothing_holds_the_vm_of_a_lost_pool() throws Exception {
        vms.set(vmList(pooled("vm-1", "Running")));
        var trigger = trigger().filter(prop("tags:prod")).build();
        var connection = ready(trigger);
        vms.set(vmList());

        connection.send("update", pooled("vm-1", "Halted"));
        Eventually.await("the pool to be reported lost", WAIT, () -> !poolWarnings().isEmpty());
        Thread.sleep(300);

        assertThat(results, empty());
    }
}
