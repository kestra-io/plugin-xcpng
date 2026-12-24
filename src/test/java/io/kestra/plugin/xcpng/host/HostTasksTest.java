package io.kestra.plugin.xcpng.host;

import io.kestra.plugin.xcpng.AbstractXoStubTest;
import io.kestra.plugin.xcpng.XoStubServer.Response;
import org.junit.jupiter.api.Test;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertThrows;

class HostTasksTest extends AbstractXoStubTest {
    private static final String HOST = "3d6764fe-dc88-42bf-9147-c87d54a73f21";

    private ListHosts.ListHostsBuilder<?, ?> listHosts() {
        return ListHosts.builder().id(id()).type(ListHosts.class.getName()).url(prop(stub.url())).token(prop(TOKEN));
    }

    private EnableHost.EnableHostBuilder<?, ?> enable() {
        return EnableHost.builder().id(id()).type(EnableHost.class.getName()).url(prop(stub.url())).token(prop(TOKEN)).hostId(prop(HOST));
    }

    private DisableHost.DisableHostBuilder<?, ?> disable() {
        return DisableHost.builder().id(id()).type(DisableHost.class.getName()).url(prop(stub.url())).token(prop(TOKEN)).hostId(prop(HOST));
    }

    @Test
    void list_hosts_returns_the_hosts_with_the_default_fields() throws Exception {
        stub.on("GET", "/hosts", Response.json(200, "[{\"id\":\"" + HOST + "\",\"name_label\":\"node-01\",\"enabled\":false,\"power_state\":\"Running\",\"address\":\"10.0.0.11\",\"version\":\"8.3.0\"}]"));

        var output = listHosts().filter(prop("enabled:false")).build().run(runContext());

        assertThat(output.getSize(), is(1));
        assertThat(output.getItems().getFirst().get("enabled"), is(false));
        var query = URLDecoder.decode(stub.requests("GET", "/hosts").getFirst().query(), StandardCharsets.UTF_8);
        assertThat(query, containsString("fields=id,name_label,name_description,power_state,enabled,address,version"));
        assertThat(query, containsString("filter=enabled:false"));
    }

    @Test
    void list_hosts_explains_a_403() {
        stub.on("GET", "/hosts", Response.json(403, "{\"error\":\"forbidden\"}"));

        var e = assertThrows(IllegalStateException.class, () -> listHosts().build().run(runContext()));

        assertThat(e.getMessage(), containsString("HTTP 403"));
        assertThat(e.getMessage(), containsString("ACLs"));
    }

    @Test
    void enable_a_host_waits_for_the_xo_task() throws Exception {
        stub.on("POST", "/hosts/" + HOST + "/actions/enable", Response.accepted("t-enable"))
            .on("GET", "/tasks/t-enable", Response.json(200, taskJson("t-enable", "success", "null")))
            .on("GET", "/hosts/" + HOST, hostEnabled(true));

        var output = enable().build().run(runContext());

        assertThat(output.getTaskId(), is("t-enable"));
        assertThat(output.getStatus(), is("success"));
        assertThat(output.getEnabled(), is(true));
        assertThat(stub.requests("POST", "/hosts/" + HOST + "/actions/enable").getFirst().body(), is(""));
        assertThat(stub.requests("GET", "/hosts/" + HOST).getFirst().query(), is("fields=enabled"));
    }

    @Test
    void enable_a_host_without_waiting_returns_the_task_id_as_pending() throws Exception {
        stub.on("POST", "/hosts/" + HOST + "/actions/enable", new Response(202, "", Map.of("Location", "/rest/v0/tasks/t-enable")));

        var output = enable().waitForCompletion(prop(false)).build().run(runContext());

        assertThat(output.getTaskId(), is("t-enable"));
        assertThat(output.getStatus(), is("pending"));
        assertThat(output.getEnabled(), nullValue());
        assertThat(stub.requests("GET", "/hosts/" + HOST), empty());
    }

    @Test
    void enable_fails_with_the_xo_message_when_the_xo_task_fails() {
        stub.on("POST", "/hosts/" + HOST + "/actions/enable", Response.accepted("t-enable"))
            .on("GET", "/tasks/t-enable", Response.json(200, taskJson("t-enable", "failure", "{\"message\":\"HOST_NOT_LIVE\"}")));

        var e = assertThrows(IllegalStateException.class, () -> enable().build().run(runContext()));

        assertThat(e.getMessage(), containsString("'t-enable'"));
        assertThat(e.getMessage(), containsString("HOST_NOT_LIVE"));
    }

    @Test
    void enable_explains_a_403_and_a_404() {
        stub.on("POST", "/hosts/" + HOST + "/actions/enable", Response.json(403, "{\"error\":\"Forbidden\"}"));
        var forbidden = assertThrows(IllegalStateException.class, () -> enable().build().run(runContext()));
        assertThat(forbidden.getMessage(), containsString("enable host " + HOST));
        assertThat(forbidden.getMessage(), containsString("ACLs"));

        stub.on("POST", "/hosts/" + HOST + "/actions/enable", Response.json(404, "{\"error\":\"no such host\"}"));
        var missing = assertThrows(IllegalStateException.class, () -> enable().build().run(runContext()));
        assertThat(missing.getMessage(), containsString("HTTP 404"));
        assertThat(missing.getMessage(), containsString("6.11.0"));
    }

    @Test
    void disable_a_host_only_posts_no_body_by_default() throws Exception {
        stub.on("POST", "/hosts/" + HOST + "/actions/disable", Response.accepted("t-disable"))
            .on("GET", "/tasks/t-disable", Response.json(200, taskJson("t-disable", "success", "null")))
            .on("GET", "/hosts/" + HOST, hostEnabled(false));

        var output = disable().build().run(runContext());

        assertThat(output.getStatus(), is("success"));
        assertThat(stub.requests("POST", "/hosts/" + HOST + "/actions/disable").getFirst().body(), is(""));
    }

    @Test
    void disable_with_evacuate_asks_xo_to_migrate_the_vms() throws Exception {
        stub.on("POST", "/hosts/" + HOST + "/actions/disable", Response.accepted("t-disable"))
            .on("GET", "/tasks/t-disable", Response.json(200, taskJson("t-disable", "success", "null")))
            .on("GET", "/hosts/" + HOST, hostEnabled(false));

        disable().evacuate(prop(true)).build().run(runContext());

        assertThat(stub.requests("POST", "/hosts/" + HOST + "/actions/disable").getFirst().body(), is("{\"evacuate\":true}"));
    }

    @Test
    void disable_with_evacuate_and_force_keeps_going_on_migration_errors() throws Exception {
        stub.on("POST", "/hosts/" + HOST + "/actions/disable", Response.accepted("t-disable"))
            .on("GET", "/tasks/t-disable", Response.json(200, taskJson("t-disable", "success", "null")))
            .on("GET", "/hosts/" + HOST, hostEnabled(false));

        var logs = new CopyOnWriteArrayList<String>();
        disable().evacuate(prop(true)).force(prop(true)).build().run(runContext(logs));

        assertThat(logs, hasItem(startsWith("warn: 'force: true'")));

        assertThat(stub.requests("POST", "/hosts/" + HOST + "/actions/disable").getFirst().body(), is("{\"evacuate\":true,\"force\":true}"));
    }

    @Test
    void force_without_evacuate_is_refused_before_any_call() {
        var e = assertThrows(IllegalArgumentException.class, () -> disable().force(prop(true)).build().run(runContext()));

        assertThat(e.getMessage(), containsString("'force' only applies to an evacuation"));
        assertThat(stub.requests(), empty());
    }

    @Test
    void disable_fails_with_the_xo_message_when_the_evacuation_fails() {
        stub.on("POST", "/hosts/" + HOST + "/actions/disable", Response.accepted("t-disable"))
            .on("GET", "/tasks/t-disable", Response.json(200, taskJson("t-disable", "failure", "{\"message\":\"cannot evacuate vm-1\"}")));

        var e = assertThrows(IllegalStateException.class, () -> disable().evacuate(prop(true)).build().run(runContext()));

        assertThat(e.getMessage(), containsString("cannot evacuate vm-1"));
    }

    @Test
    void disable_explains_a_403_and_a_422() {
        stub.on("POST", "/hosts/" + HOST + "/actions/disable", Response.json(403, "{\"error\":\"Forbidden\"}"));
        var forbidden = assertThrows(IllegalStateException.class, () -> disable().evacuate(prop(true)).build().run(runContext()));
        assertThat(forbidden.getMessage(), containsString("disable host " + HOST));
        assertThat(forbidden.getMessage(), containsString("HTTP 403"));

        stub.on("POST", "/hosts/" + HOST + "/actions/disable", Response.json(422, "{\"error\":\"invalid parameters\"}"));
        var invalid = assertThrows(IllegalStateException.class, () -> disable().build().run(runContext()));
        assertThat(invalid.getMessage(), containsString("HTTP 422"));
        assertThat(invalid.getMessage(), containsString("Check the request properties"));
    }

    @Test
    void enable_waits_until_xo_shows_the_host_enabled() throws Exception {
        var reads = new AtomicInteger();
        stub.on("POST", "/hosts/" + HOST + "/actions/enable", Response.accepted("t-enable"))
            .on("GET", "/tasks/t-enable", Response.json(200, taskJson("t-enable", "success", "null")))
            .on("GET", "/hosts/" + HOST, request -> switch (reads.incrementAndGet()) {
                case 1 -> Response.json(500, "{\"error\":\"boom\"}");
                case 2 -> hostEnabled(false);
                default -> hostEnabled(true);
            });
        var logs = new CopyOnWriteArrayList<String>();

        var output = enable().build().run(runContext(logs));

        assertThat(output.getEnabled(), is(true));
        assertThat(reads.get(), is(3));
        assertThat(logs, not(hasItem(startsWith("warn:"))));
    }

    @Test
    void disable_succeeds_with_a_warning_when_xo_never_shows_the_new_state() throws Exception {
        stub.on("POST", "/hosts/" + HOST + "/actions/disable", Response.accepted("t-disable"))
            .on("GET", "/tasks/t-disable", Response.json(200, taskJson("t-disable", "success", "null")))
            .on("GET", "/hosts/" + HOST, hostEnabled(true));
        var logs = new CopyOnWriteArrayList<String>();

        var output = disable().build().run(runContext(logs));

        assertThat(output.getStatus(), is("success"));
        assertThat(output.getEnabled(), is(true));
        assertThat(logs, hasItem(containsString("still does not show host " + HOST + " with enabled=false")));
    }

    @Test
    void enable_stops_reading_a_host_it_may_not_read() throws Exception {
        stub.on("POST", "/hosts/" + HOST + "/actions/enable", Response.accepted("t-enable"))
            .on("GET", "/tasks/t-enable", Response.json(200, taskJson("t-enable", "success", "null")))
            .on("GET", "/hosts/" + HOST, Response.json(403, "{\"error\":\"forbidden\"}"));
        var logs = new CopyOnWriteArrayList<String>();

        var output = enable().build().run(runContext(logs));

        assertThat(output.getStatus(), is("success"));
        assertThat(output.getEnabled(), is(nullValue()));
        assertThat(stub.requests("GET", "/hosts/" + HOST), hasSize(1));
        assertThat(logs.stream().filter(line -> line.startsWith("warn:")).toList(), contains(containsString("HTTP 403")));
        assertThat(logs, not(hasItem(containsString("after PT10S"))));
    }

    private static Response hostEnabled(boolean enabled) {
        return Response.json(200, "{\"enabled\":" + enabled + "}");
    }

    @Test
    void the_host_id_is_required() {
        var task = EnableHost.builder().id(id()).type(EnableHost.class.getName()).url(prop(stub.url())).token(prop(TOKEN)).build();

        var e = assertThrows(IllegalArgumentException.class, () -> task.run(runContext()));

        assertThat(e.getMessage(), containsString("'hostId' is required"));
    }
}
