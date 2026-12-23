package io.kestra.plugin.xcpng.vm;

import io.kestra.core.serializers.JacksonMapper;
import io.kestra.plugin.xcpng.AbstractXoStubTest;
import io.kestra.plugin.xcpng.XoClient;
import io.kestra.plugin.xcpng.XoClientFactory;
import io.kestra.plugin.xcpng.XoConnection;
import io.kestra.plugin.xcpng.XoStubServer.Response;
import io.kestra.plugin.xcpng.vm.AbstractVmTrigger.Change;
import io.kestra.plugin.xcpng.vm.AbstractVmTrigger.EventType;
import org.junit.jupiter.api.Test;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;

class VmWatchTest extends AbstractXoStubTest {
    private final AtomicReference<Response> vms = new AtomicReference<>(Response.json(200, "[]"));

    private XoClient client() {
        return XoClientFactory.create(new XoConnection(stub.url() + "/rest/v0", TOKEN, null, null, false, Duration.ofSeconds(5), Duration.ofSeconds(5)));
    }

    private VmWatch watch(RealtimeTrigger.RealtimeTriggerBuilder<?, ?> trigger) throws Exception {
        stub.on("GET", "/vms", request -> vms.get());
        return VmWatch.of(runContext(), trigger.id(id()).type(RealtimeTrigger.class.getName()).url(prop(stub.url())).token(prop(TOKEN)).build());
    }

    private VmWatch watch() throws Exception {
        return watch(RealtimeTrigger.builder());
    }

    private static String vm(String id, String name, String power) {
        return "{\"id\":\"" + id + "\",\"name_label\":\"" + name + "\",\"power_state\":\"" + power + "\"}";
    }

    private static Optional<Change> apply(VmWatch watch, XoClient client, String event, String data) throws Exception {
        // received well after the last listing
        return apply(watch, client, event, data, System.nanoTime() + VmWatch.SETTLE.toNanos() * 2);
    }

    private static Optional<Change> apply(VmWatch watch, XoClient client, String event, String data, long receivedAt) throws Exception {
        return watch.apply(client, event, JacksonMapper.ofJson().readTree(data), receivedAt);
    }

    private static String summary(Optional<Change> change) {
        return change.map(c -> c.getEventType() + ":" + c.getId()).orElse("none");
    }

    @Test
    void the_baseline_lists_the_watched_vms_and_reports_nothing() throws Exception {
        vms.set(Response.json(200, "[" + vm("vm-1", "web-01", "Running") + "]"));
        var watch = watch();

        try (var client = client()) {
            assertThat(watch.hasBaseline(), is(false));
            assertThat(watch.baseline(client), is(1));
            assertThat(watch.hasBaseline(), is(true));
        }
        var query = URLDecoder.decode(stub.requests("GET", "/vms").getFirst().query(), StandardCharsets.UTF_8);
        assertThat(query, containsString("fields=id,name_label,power_state"));
    }

    @Test
    void an_add_event_for_an_unknown_vm_is_an_addition_with_its_watched_fields() throws Exception {
        var watch = watch();

        try (var client = client()) {
            watch.baseline(client);

            var change = apply(watch, client, "add", vm("vm-1", "web-01", "Running"));

            assertThat(summary(change), is("ADD:vm-1"));
            assertThat(change.orElseThrow().getVm(), is(Map.of("id", "vm-1", "name_label", "web-01", "power_state", "Running")));
        }
        // the event carried every watched field: XO is not asked again
        assertThat(stub.requests("GET", "/vms"), hasSize(1));
    }

    @Test
    void an_update_that_changes_a_watched_field_is_an_update_and_a_replay_is_nothing() throws Exception {
        vms.set(Response.json(200, "[" + vm("vm-1", "web-01", "Running") + "]"));
        var watch = watch();

        try (var client = client()) {
            watch.baseline(client);

            assertThat(summary(apply(watch, client, "update", vm("vm-1", "web-01", "Halted"))), is("UPDATE:vm-1"));
            assertThat(summary(apply(watch, client, "update", vm("vm-1", "web-01", "Halted"))), is("none"));
            assertThat(summary(apply(watch, client, "add", vm("vm-1", "web-01", "Halted"))), is("none"));
        }
    }

    @Test
    void a_watched_field_missing_from_an_update_is_gone_as_the_polling_trigger_reports_it() throws Exception {
        vms.set(Response.json(200, "[{\"id\":\"vm-1\",\"power_state\":\"Running\",\"mainIpAddress\":\"10.0.0.1\"}]"));
        var watch = watch(RealtimeTrigger.builder().fields(prop(List.of("power_state", "mainIpAddress"))));

        try (var client = client()) {
            watch.baseline(client);
            var polledBefore = watch.fetch(client).vms();
            // XO picks the subscribed fields off the VM: one that became undefined is not in the event
            var event = "{\"$subscription\":\"VM\",\"id\":\"vm-1\",\"power_state\":\"Running\"}";

            var change = apply(watch, client, "update", event);

            vms.set(Response.json(200, "[{\"id\":\"vm-1\",\"power_state\":\"Running\"}]"));
            var polled = VmWatch.diff(polledBefore, watch.fetch(client).vms());
            assertThat(summary(change), is("UPDATE:vm-1"));
            assertThat(change.orElseThrow().getVm(), is(Map.of("id", "vm-1", "power_state", "Running")));
            assertThat(List.of(change.orElseThrow()), is(polled));
        }
    }

    @Test
    void an_event_queued_before_a_resync_does_not_report_an_older_state() throws Exception {
        vms.set(Response.json(200, "[" + vm("vm-1", "web-01", "Halted") + "]"));
        var watch = watch();

        try (var client = client()) {
            watch.baseline(client);
            var queuedAt = System.nanoTime();
            vms.set(Response.json(200, "[" + vm("vm-1", "web-01", "Running") + "]"));
            assertThat(watch.resync(client), hasSize(1));

            // queued while the listing was in flight: an intermediate state, then the one the listing saw
            assertThat(summary(apply(watch, client, "update", vm("vm-1", "web-01", "Paused"), queuedAt)), is("none"));
            assertThat(summary(apply(watch, client, "update", vm("vm-1", "web-01", "Running"), queuedAt)), is("none"));
            assertThat(summary(apply(watch, client, "remove", "{\"id\":\"vm-1\"}", queuedAt)), is("none"));
        }
    }

    @Test
    void an_event_received_before_xo_answered_for_its_vm_is_not_trusted_either() throws Exception {
        vms.set(Response.json(200, "[" + vm("vm-1", "web-01", "Halted") + "]"));
        var watch = watch();

        try (var client = client()) {
            watch.baseline(client);
            var early = System.nanoTime();
            vms.set(Response.json(200, "[" + vm("vm-1", "web-01", "Running") + "]"));
            // received well after the baseline, but before XO is asked about this VM
            Thread.sleep(VmWatch.SETTLE.toMillis() + 100);
            var queuedAt = System.nanoTime();

            var change = apply(watch, client, "update", vm("vm-1", "web-01", "Paused"), early);

            assertThat(summary(change), is("UPDATE:vm-1"));
            assertThat(change.orElseThrow().getVm().get("power_state"), is("Running"));
            assertThat(summary(apply(watch, client, "update", vm("vm-1", "web-01", "Paused"), queuedAt)), is("none"));
        }
    }

    @Test
    void a_change_to_a_field_that_is_not_watched_is_nothing() throws Exception {
        vms.set(Response.json(200, "[{\"id\":\"vm-1\",\"power_state\":\"Running\"}]"));
        var watch = watch(RealtimeTrigger.builder().fields(prop(List.of("power_state"))));

        try (var client = client()) {
            watch.baseline(client);

            assertThat(summary(apply(watch, client, "update", "{\"id\":\"vm-1\",\"power_state\":\"Running\",\"name_label\":\"renamed\"}")), is("none"));
        }
    }

    @Test
    void a_remove_event_reports_the_last_known_fields_and_an_unknown_vm_is_ignored() throws Exception {
        vms.set(Response.json(200, "[" + vm("vm-1", "web-01", "Running") + "]"));
        var watch = watch();

        try (var client = client()) {
            watch.baseline(client);

            var removed = apply(watch, client, "remove", "{\"id\":\"vm-1\"}");
            var again = apply(watch, client, "remove", "{\"id\":\"vm-1\"}");
            var unknown = apply(watch, client, "remove", "{\"id\":\"vm-9\"}");

            assertThat(summary(removed), is("REMOVE:vm-1"));
            assertThat(removed.orElseThrow().getVm().get("name_label"), is("web-01"));
            assertThat(again.isPresent(), is(false));
            assertThat(unknown.isPresent(), is(false));
        }
    }

    @Test
    void an_event_without_a_vm_id_is_ignored() throws Exception {
        var watch = watch();

        try (var client = client()) {
            watch.baseline(client);

            assertThat(apply(watch, client, "update", "{\"power_state\":\"Halted\"}").isPresent(), is(false));
            assertThat(apply(watch, client, "update", "[1]").isPresent(), is(false));
        }
    }

    @Test
    void the_name_pattern_decides_which_vms_are_watched_and_a_rename_out_of_it_is_a_removal() throws Exception {
        vms.set(Response.json(200, "[" + vm("vm-1", "web-01", "Running") + "," + vm("vm-2", "db-01", "Running") + "]"));
        var watch = watch(RealtimeTrigger.builder().nameRegex(prop("^web-")));

        try (var client = client()) {
            assertThat(watch.baseline(client), is(1));

            assertThat(summary(apply(watch, client, "add", vm("vm-3", "db-02", "Running"))), is("none"));
            assertThat(summary(apply(watch, client, "add", vm("vm-4", "web-02", "Running"))), is("ADD:vm-4"));
            assertThat(summary(apply(watch, client, "update", vm("vm-1", "api-01", "Running"))), is("REMOVE:vm-1"));
            assertThat(summary(apply(watch, client, "update", vm("vm-2", "web-03", "Running"))), is("ADD:vm-2"));
        }
    }

    @Test
    void the_name_is_fetched_for_the_pattern_even_when_it_is_not_a_watched_field() throws Exception {
        vms.set(Response.json(200, "[{\"id\":\"vm-1\",\"name_label\":\"web-01\",\"power_state\":\"Running\"}]"));
        var watch = watch(RealtimeTrigger.builder().nameRegex(prop("^web-")).fields(prop(List.of("power_state"))));

        try (var client = client()) {
            watch.baseline(client);

            assertThat(watch.fetchedFields(), is(List.of("power_state", "id", "name_label", "$pool")));
            var change = apply(watch, client, "update", "{\"id\":\"vm-1\",\"name_label\":\"web-01\",\"power_state\":\"Halted\"}");

            assertThat(summary(change), is("UPDATE:vm-1"));
            assertThat(change.orElseThrow().getVm().keySet(), is(java.util.Set.of("power_state", "id")));
        }
    }

    @Test
    void with_a_filter_xo_is_asked_whether_the_vm_matches_and_the_answer_is_authoritative() throws Exception {
        var matching = new AtomicReference<>("[]");
        stub.on("GET", "/vms", request -> {
            var query = URLDecoder.decode(request.query(), StandardCharsets.UTF_8);
            return Response.json(200, query.contains("id:vm-1") ? matching.get() : "[]");
        });
        var watch = VmWatch.of(runContext(), RealtimeTrigger.builder().id(id()).type(RealtimeTrigger.class.getName())
            .url(prop(stub.url())).token(prop(TOKEN)).filter(prop("tags:prod power_state:Running")).build());

        try (var client = client()) {
            watch.baseline(client);

            assertThat(summary(apply(watch, client, "add", vm("vm-1", "web-01", "Halted"))), is("none"));
            matching.set("[" + vm("vm-1", "web-01", "Running") + "]");
            assertThat(summary(apply(watch, client, "update", vm("vm-1", "web-01", "Running"))), is("ADD:vm-1"));
            matching.set("[]");
            assertThat(summary(apply(watch, client, "update", vm("vm-1", "web-01", "Halted"))), is("REMOVE:vm-1"));
        }
        var queries = stub.requests("GET", "/vms").stream().map(request -> URLDecoder.decode(request.query(), StandardCharsets.UTF_8)).toList();
        assertThat(queries.get(1), containsString("filter=(tags:prod power_state:Running) id:vm-1"));
    }

    @Test
    void a_resync_reports_what_changed_since_the_last_known_state_once() throws Exception {
        vms.set(Response.json(200, "[" + vm("vm-1", "web-01", "Running") + "," + vm("vm-2", "web-02", "Running") + "]"));
        var watch = watch();

        try (var client = client()) {
            watch.baseline(client);
            vms.set(Response.json(200, "[" + vm("vm-1", "web-01", "Halted") + "," + vm("vm-3", "web-03", "Running") + "]"));

            var changes = watch.resync(client);

            assertThat(changes.stream().map(change -> change.getEventType() + ":" + change.getId()).toList(), is(List.of("UPDATE:vm-1", "ADD:vm-3", "REMOVE:vm-2")));
            assertThat(watch.resync(client), empty());
            // a replayed event is no longer news either
            assertThat(summary(apply(watch, client, "add", vm("vm-3", "web-03", "Running"))), is("none"));
        }
    }

    @Test
    void event_types_are_the_ones_of_the_polling_trigger() {
        assertThat(Trigger.EventType.ADD, is(EventType.ADD));
        assertThat(RealtimeTrigger.EventType.REMOVE, is(EventType.REMOVE));
    }
}
