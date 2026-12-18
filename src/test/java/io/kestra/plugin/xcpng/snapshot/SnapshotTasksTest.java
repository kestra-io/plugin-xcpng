package io.kestra.plugin.xcpng.snapshot;

import io.kestra.plugin.xcpng.AbstractXoStubTest;
import io.kestra.plugin.xcpng.XoStubServer.Response;
import org.junit.jupiter.api.Test;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;

class SnapshotTasksTest extends AbstractXoStubTest {
    @Test
    void create_snapshot_returns_the_snapshot_id() throws Exception {
        stub.on("POST", "/vms/vm-1/actions/snapshot", new Response(202, "", Map.of("Location", "/rest/v0/tasks/t-snap")))
            .on("GET", "/tasks/t-snap", Response.json(200, taskJson("t-snap", "success", "{\"id\":\"snap-1\"}")));

        var output = CreateVmSnapshot.builder().id(id()).type(CreateVmSnapshot.class.getName()).url(prop(stub.url())).token(prop(TOKEN))
            .vmId(prop("vm-1")).nameLabel(prop("before-change")).build().run(runContext());

        assertThat(output.getSnapshotId(), is("snap-1"));
        assertThat(output.getTaskId(), is("t-snap"));
        assertThat(stub.requests("POST", "/vms/vm-1/actions/snapshot").getFirst().body(), containsString("\"name_label\":\"before-change\""));
    }

    private CreateVmSnapshot.Output snapshot(Response response) throws Exception {
        stub.on("POST", "/vms/vm-1/actions/snapshot", response)
            .on("GET", "/tasks/t-snap", Response.json(200, taskJson("t-snap", "success", "{\"id\":\"snap-1\"}")));

        return CreateVmSnapshot.builder().id(id()).type(CreateVmSnapshot.class.getName()).url(prop(stub.url())).token(prop(TOKEN))
            .vmId(prop("vm-1")).build().run(runContext());
    }

    @Test
    void create_snapshot_reads_the_task_id_from_the_body_alone() throws Exception {
        assertThat(snapshot(Response.json(202, "{\"taskId\":\"t-snap\"}")).getSnapshotId(), is("snap-1"));
    }

    @Test
    void create_snapshot_reads_the_task_id_from_the_location_alone() throws Exception {
        assertThat(snapshot(new Response(202, "", Map.of("Location", "/rest/v0/tasks/t-snap"))).getSnapshotId(), is("snap-1"));
    }

    @Test
    void create_snapshot_prefers_the_body_when_both_are_present() throws Exception {
        assertThat(snapshot(new Response(202, "{\"taskId\":\"t-snap\"}", Map.of("Location", "/rest/v0/tasks/other"))).getTaskId(), is("t-snap"));
    }

    @Test
    void create_snapshot_accepts_a_plain_string_task_result() throws Exception {
        stub.on("POST", "/vms/vm-1/actions/snapshot", Response.json(202, "{\"taskId\":\"t-snap\"}"))
            .on("GET", "/tasks/t-snap", Response.json(200, taskJson("t-snap", "success", "\"snap-plain\"")));

        var output = CreateVmSnapshot.builder().id(id()).type(CreateVmSnapshot.class.getName()).url(prop(stub.url())).token(prop(TOKEN))
            .vmId(prop("vm-1")).build().run(runContext());

        assertThat(output.getSnapshotId(), is("snap-plain"));
    }

    @Test
    void create_snapshot_surfaces_http_errors() {
        stub.on("POST", "/vms/vm-1/actions/snapshot", Response.json(403, "{\"error\":\"nope\"}"));

        var e = org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, () -> CreateVmSnapshot.builder().id(id())
            .type(CreateVmSnapshot.class.getName()).url(prop(stub.url())).token(prop(TOKEN)).vmId(prop("vm-1")).build().run(runContext()));

        assertThat(e.getMessage(), containsString("HTTP 403"));
    }

    @Test
    void list_snapshots_of_a_vm_filters_on_the_source_vm() throws Exception {
        stub.on("GET", "/vm-snapshots", Response.json(200, "[{\"id\":\"snap-1\",\"name_label\":\"s\",\"snapshot_time\":1700000000}]"));

        var output = ListVmSnapshots.builder().id(id()).type(ListVmSnapshots.class.getName()).url(prop(stub.url())).token(prop(TOKEN))
            .vmId(prop("vm-1")).filter(prop("name_label:s")).build().run(runContext());

        assertThat(output.getSize(), is(1));
        assertThat(output.getItems().getFirst().get("id"), is("snap-1"));
        var query = URLDecoder.decode(stub.requests("GET", "/vm-snapshots").getFirst().query(), StandardCharsets.UTF_8);
        assertThat(query, containsString("filter=$snapshot_of:vm-1 name_label:s"));
    }

    @Test
    void delete_snapshot() throws Exception {
        stub.on("DELETE", "/vm-snapshots/snap-1", Response.noContent());

        DeleteVmSnapshot.builder().id(id()).type(DeleteVmSnapshot.class.getName()).url(prop(stub.url())).token(prop(TOKEN))
            .snapshotId(prop("snap-1")).build().run(runContext());

        assertThat(stub.requests("DELETE", "/vm-snapshots/snap-1"), hasSize(1));
    }

    @Test
    void revert_snapshot_sends_the_snapshot_and_the_safety_flag() throws Exception {
        stub.on("POST", "/vms/vm-1/actions/revert_snapshot", Response.accepted("t-revert"))
            .on("GET", "/tasks/t-revert", Response.json(200, taskJson("t-revert", "success", "{}")));

        var output = RevertVmSnapshot.builder().id(id()).type(RevertVmSnapshot.class.getName()).url(prop(stub.url())).token(prop(TOKEN))
            .vmId(prop("vm-1")).snapshotId(prop("snap-1")).snapshotBefore(prop(true)).build().run(runContext());

        assertThat(output.getStatus(), is("success"));
        var body = stub.requests("POST", "/vms/vm-1/actions/revert_snapshot").getFirst().body();
        assertThat(body, containsString("\"snapshotId\":\"snap-1\""));
        assertThat(body, containsString("\"snapshotBefore\":true"));
    }
}
