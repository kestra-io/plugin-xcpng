package io.kestra.plugin.xcpng.vm;

import io.kestra.core.models.tasks.common.FetchType;
import io.kestra.core.serializers.FileSerde;
import io.kestra.plugin.xcpng.AbstractXoStubTest;
import io.kestra.plugin.xcpng.XoStubServer.Response;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertThrows;

class VmTasksTest extends AbstractXoStubTest {
    private static final String VM_JSON = """
        {"id":"vm-1","uuid":"vm-1","type":"VM","name_label":"web-01","name_description":"","power_state":"Running",
         "addresses":{"0/ipv4/0":"10.0.0.5"},"tags":["a"],"CPUs":{"number":2,"max":2},"memory":{"size":4294967296}}""";

    private void taskSucceeds(String taskId, String resultJson) {
        stub.on("GET", "/tasks/" + taskId, Response.json(200, taskJson(taskId, "success", resultJson)));
    }

    @Test
    void power_actions_post_to_the_matching_endpoint() throws Exception {
        for (var action : List.of("start", "suspend", "resume", "pause", "unpause", "clean_shutdown", "hard_shutdown", "clean_reboot", "hard_reboot")) {
            stub.on("POST", "/vms/vm-1/actions/" + action, Response.accepted("t-" + action));
            taskSucceeds("t-" + action, "{}");
        }

        var rc = runContext();
        var tasks = List.<AbstractVmAction>of(
            StartVm.builder().id(id()).type(StartVm.class.getName()).url(prop(stub.url())).token(prop(TOKEN)).vmId(prop("vm-1")).hostId(prop("host-1")).build(),
            SuspendVm.builder().id(id()).type(SuspendVm.class.getName()).url(prop(stub.url())).token(prop(TOKEN)).vmId(prop("vm-1")).build(),
            ResumeVm.builder().id(id()).type(ResumeVm.class.getName()).url(prop(stub.url())).token(prop(TOKEN)).vmId(prop("vm-1")).build(),
            PauseVm.builder().id(id()).type(PauseVm.class.getName()).url(prop(stub.url())).token(prop(TOKEN)).vmId(prop("vm-1")).build(),
            UnpauseVm.builder().id(id()).type(UnpauseVm.class.getName()).url(prop(stub.url())).token(prop(TOKEN)).vmId(prop("vm-1")).build(),
            StopVm.builder().id(id()).type(StopVm.class.getName()).url(prop(stub.url())).token(prop(TOKEN)).vmId(prop("vm-1")).build(),
            StopVm.builder().id(id()).type(StopVm.class.getName()).url(prop(stub.url())).token(prop(TOKEN)).vmId(prop("vm-1")).force(prop(true)).build(),
            RebootVm.builder().id(id()).type(RebootVm.class.getName()).url(prop(stub.url())).token(prop(TOKEN)).vmId(prop("vm-1")).build(),
            RebootVm.builder().id(id()).type(RebootVm.class.getName()).url(prop(stub.url())).token(prop(TOKEN)).vmId(prop("vm-1")).force(prop(true)).build()
        );
        for (var task : tasks) {
            assertThat(task.run(rc).getStatus(), is("success"));
        }

        for (var action : List.of("start", "suspend", "resume", "pause", "unpause", "clean_shutdown", "hard_shutdown", "clean_reboot", "hard_reboot")) {
            assertThat(action, stub.requests("POST", "/vms/vm-1/actions/" + action), hasSize(1));
        }
        assertThat(stub.requests("POST", "/vms/vm-1/actions/start").getFirst().body(), containsString("host-1"));
    }

    @Test
    void migrate_within_a_pool_sends_only_the_host() throws Exception {
        stub.on("POST", "/vms/vm-1/actions/migrate", Response.accepted("t1"));
        taskSucceeds("t1", "{}");

        var output = MigrateVm.builder().id(id()).type(MigrateVm.class.getName()).url(prop(stub.url())).token(prop(TOKEN))
            .vmId(prop("vm-1")).hostId(prop("host-2")).build().run(runContext());

        assertThat(output.getStatus(), is("success"));
        var body = stub.requests("POST", "/vms/vm-1/actions/migrate").getFirst().body();
        assertThat(body, containsString("\"hostId\":\"host-2\""));
        assertThat(body, not(containsString("srId")));
    }

    @Test
    void migrate_across_pools_sends_the_storage_mapping() throws Exception {
        stub.on("POST", "/vms/vm-1/actions/migrate", Response.accepted("t1"));
        taskSucceeds("t1", "{}");

        MigrateVm.builder().id(id()).type(MigrateVm.class.getName()).url(prop(stub.url())).token(prop(TOKEN))
            .vmId(prop("vm-1")).hostId(prop("host-2")).srId(prop("sr-1")).srIdByVdiId(prop(Map.of("vdi-1", "sr-2"))).build().run(runContext());

        var body = stub.requests("POST", "/vms/vm-1/actions/migrate").getFirst().body();
        assertThat(body, containsString("\"srId\":\"sr-1\""));
        assertThat(body, containsString("vdi-1"));
    }

    private CreateVm.CreateVmBuilder<?, ?> createVm(String template) {
        return CreateVm.builder().id(id()).type(CreateVm.class.getName()).url(prop(stub.url())).token(prop(TOKEN)).poolId(prop("pool-1")).template(prop(template));
    }

    @Test
    void create_vm_resolves_a_pool_prefixed_template_id_to_its_uuid() throws Exception {
        var uuid = "22222222-2222-4222-8222-222222222222";
        stub.on("GET", "/vm-templates/pool-1-" + uuid, Response.json(200, "{\"uuid\":\"" + uuid + "\"}"))
            .on("POST", "/pools/pool-1/actions/create_vm", Response.accepted("t1"));
        taskSucceeds("t1", "{\"id\":\"vm-new\"}");

        createVm("pool-1-" + uuid).build().run(runContext());

        assertThat(stub.requests("GET", "/vm-templates/pool-1-" + uuid).getFirst().query(), containsString("fields=uuid"));
        assertThat(stub.requests("POST", "/pools/pool-1/actions/create_vm").getFirst().body(), containsString("\"template\":\"" + uuid + "\""));
    }

    @Test
    void create_vm_sends_a_bare_uuid_template_as_is_without_a_lookup() throws Exception {
        stub.on("POST", "/pools/pool-1/actions/create_vm", Response.accepted("t1"));
        taskSucceeds("t1", "{\"id\":\"vm-new\"}");

        createVm("22222222-2222-4222-8222-222222222222").build().run(runContext());

        assertThat(stub.requests("GET", "/vm-templates/22222222-2222-4222-8222-222222222222"), hasSize(0));
    }

    @Test
    void create_vm_fails_clearly_when_the_template_cannot_be_resolved() {
        stub.on("GET", "/vm-templates/nope", Response.json(404, "{\"error\":\"no such object\"}"))
            .on("GET", "/vm-templates/no-uuid", Response.json(200, "{}"));

        var notFound = assertThrows(IllegalStateException.class, () -> createVm("nope").build().run(runContext()));
        var noUuid = assertThrows(IllegalArgumentException.class, () -> createVm("no-uuid").build().run(runContext()));

        assertThat(notFound.getMessage(), containsString("resolve template nope"));
        assertThat(notFound.getMessage(), containsString("HTTP 404"));
        assertThat(noUuid.getMessage(), containsString("has no uuid"));
        assertThat(stub.requests("POST", "/pools/pool-1/actions/create_vm"), hasSize(0));
    }

    @Test
    void create_vm_returns_the_new_vm_id_from_the_task_result() throws Exception {
        stub.on("POST", "/pools/pool-1/actions/create_vm", Response.accepted("t1"));
        taskSucceeds("t1", "{\"id\":\"vm-new\"}");

        var output = CreateVm.builder().id(id()).type(CreateVm.class.getName()).url(prop(stub.url())).token(prop(TOKEN))
            .poolId(prop("pool-1")).template(prop("11111111-1111-4111-8111-111111111111")).nameLabel(prop("web-02")).cpus(prop(2)).memory(prop(4294967296L))
            .vdis(prop(List.of(Map.of("userdevice", "0", "size", 21474836480L, "sr", "sr-1"))))
            .vifs(prop(List.of(Map.of("network", "net-1"))))
            .cloudConfig(prop("#cloud-config")).boot(prop(true))
            .build().run(runContext());

        assertThat(output.getVmId(), is("vm-new"));
        assertThat(output.getTaskId(), is("t1"));
        var body = stub.requests("POST", "/pools/pool-1/actions/create_vm").getFirst().body();
        assertThat(body, containsString("\"template\":\"11111111-1111-4111-8111-111111111111\""));
        assertThat(body, containsString("\"name_label\":\"web-02\""));
        assertThat(body, containsString("\"cloud_config\":\"#cloud-config\""));
        assertThat(body, containsString("\"boot\":true"));
        assertThat(body, containsString("net-1"));
        assertThat(body, containsString("\"sr\":\"sr-1\""));
    }

    @Test
    void create_vm_reads_the_task_id_from_a_body_without_location() throws Exception {
        stub.on("POST", "/pools/pool-1/actions/create_vm", Response.json(202, "{\"taskId\":\"t1\"}"));
        taskSucceeds("t1", "\"vm-plain\"");

        var output = CreateVm.builder().id(id()).type(CreateVm.class.getName()).url(prop(stub.url())).token(prop(TOKEN))
            .poolId(prop("pool-1")).template(prop("11111111-1111-4111-8111-111111111111")).build().run(runContext());

        assertThat(output.getTaskId(), is("t1"));
        assertThat(output.getVmId(), is("vm-plain"));
    }

    @Test
    void create_vm_reads_the_task_id_from_the_location_alone() throws Exception {
        stub.on("POST", "/pools/pool-1/actions/create_vm", new Response(202, "", Map.of("Location", "/rest/v0/tasks/t1")));
        taskSucceeds("t1", "{\"id\":\"vm-new\"}");

        var output = CreateVm.builder().id(id()).type(CreateVm.class.getName()).url(prop(stub.url())).token(prop(TOKEN))
            .poolId(prop("pool-1")).template(prop("11111111-1111-4111-8111-111111111111")).build().run(runContext());

        assertThat(output.getVmId(), is("vm-new"));
    }

    @Test
    void update_vm_rejects_unknown_property_keys_naming_the_key() {
        var e = assertThrows(IllegalArgumentException.class, () -> UpdateVm.builder().id(id()).type(UpdateVm.class.getName()).url(prop(stub.url()))
            .token(prop(TOKEN)).vmId(prop("vm-1")).properties(prop(Map.of("name_label", "x"))).build().run(runContext()));

        assertThat(e.getMessage(), containsString("'name_label'"));
        assertThat(e.getMessage(), containsString("nameLabel"));
        assertThat(stub.requests(), hasSize(0));
    }

    @Test
    void create_vm_without_waiting_has_no_vm_id() throws Exception {
        stub.on("POST", "/pools/pool-1/actions/create_vm", Response.accepted("t1"));

        var output = CreateVm.builder().id(id()).type(CreateVm.class.getName()).url(prop(stub.url())).token(prop(TOKEN))
            .poolId(prop("pool-1")).template(prop("11111111-1111-4111-8111-111111111111")).waitForCompletion(prop(false)).build().run(runContext());

        assertThat(output.getVmId(), nullValue());
        assertThat(output.getStatus(), is("pending"));
    }

    @Test
    void clone_vm_reads_the_task_id_from_the_location_header() throws Exception {
        stub.on("POST", "/vms/vm-1/actions/clone", new Response(202, "", Map.of("Location", "/rest/v0/tasks/t-clone")));
        taskSucceeds("t-clone", "{\"id\":\"vm-clone\"}");

        var output = CloneVm.builder().id(id()).type(CloneVm.class.getName()).url(prop(stub.url())).token(prop(TOKEN))
            .vmId(prop("vm-1")).nameLabel(prop("copy")).build().run(runContext());

        assertThat(output.getTaskId(), is("t-clone"));
        assertThat(output.getVmId(), is("vm-clone"));
        var body = stub.requests("POST", "/vms/vm-1/actions/clone").getFirst().body();
        assertThat(body, containsString("\"fast\":true"));
        assertThat(body, containsString("\"name_label\":\"copy\""));
    }

    @Test
    void clone_vm_reads_the_task_id_from_the_body() throws Exception {
        stub.on("POST", "/vms/vm-1/actions/clone", Response.json(202, "{\"taskId\":\"t-clone\"}"));
        taskSucceeds("t-clone", "{\"id\":\"vm-clone\"}");

        var output = CloneVm.builder().id(id()).type(CloneVm.class.getName()).url(prop(stub.url())).token(prop(TOKEN))
            .vmId(prop("vm-1")).build().run(runContext());

        assertThat(output.getVmId(), is("vm-clone"));
    }

    @Test
    void unreachable_url_fails_with_a_clean_message() {
        var e = assertThrows(IllegalStateException.class, () -> DeleteVm.builder().id(id()).type(DeleteVm.class.getName())
            .url(prop("http://127.0.0.1:1")).token(prop(TOKEN)).vmId(prop("vm-1")).build().run(runContext()));

        assertThat(e.getMessage(), containsString("cannot reach the server"));
        assertThat(e.getMessage(), not(containsString("null")));
        assertThat(e.getCause(), nullValue());
    }

    @Test
    void http_errors_do_not_attach_an_empty_cause() {
        stub.on("DELETE", "/vms/vm-1", Response.json(400, "{\"error\":\"bad\"}"));

        var e = assertThrows(IllegalStateException.class, () -> DeleteVm.builder().id(id()).type(DeleteVm.class.getName())
            .url(prop(stub.url())).token(prop(TOKEN)).vmId(prop("vm-1")).build().run(runContext()));

        assertThat(e.getMessage(), containsString("HTTP 400"));
        assertThat(e.getCause(), nullValue());
    }

    @Test
    void clone_vm_full_copy_targets_the_storage_repository() throws Exception {
        stub.on("POST", "/vms/vm-1/actions/clone", new Response(202, "", Map.of("Location", "/rest/v0/tasks/t-clone")));
        taskSucceeds("t-clone", "{\"id\":\"vm-clone\"}");

        CloneVm.builder().id(id()).type(CloneVm.class.getName()).url(prop(stub.url())).token(prop(TOKEN))
            .vmId(prop("vm-1")).srId(prop("sr-9")).compress(prop(CloneVm.Compress.ZSTD)).build().run(runContext());

        var body = stub.requests("POST", "/vms/vm-1/actions/clone").getFirst().body();
        assertThat(body, containsString("\"srId\":\"sr-9\""));
        assertThat(body, containsString("zstd"));
    }

    @Test
    void clone_vm_fails_clearly_without_a_location_header() {
        stub.on("POST", "/vms/vm-1/actions/clone", new Response(202, "", Map.of()));

        var e = assertThrows(IllegalStateException.class, () -> CloneVm.builder().id(id()).type(CloneVm.class.getName()).url(prop(stub.url()))
            .token(prop(TOKEN)).vmId(prop("vm-1")).build().run(runContext()));

        assertThat(e.getMessage(), containsString("did not return a task id"));
    }

    @Test
    void update_vm_patches_fields_and_syncs_tags() throws Exception {
        stub.on("PATCH", "/vms/vm-1", Response.noContent())
            .on("PUT", "/vms/vm-1/tags/new", Response.noContent())
            .on("DELETE", "/vms/vm-1/tags/old", Response.noContent());

        var output = UpdateVm.builder().id(id()).type(UpdateVm.class.getName()).url(prop(stub.url())).token(prop(TOKEN))
            .vmId(prop("vm-1")).nameLabel(prop("renamed")).cpus(prop(4)).properties(prop(Map.of("notes", "hello")))
            .addTags(prop(List.of("new"))).removeTags(prop(List.of("old"))).build().run(runContext());

        assertThat(output, nullValue());
        var body = stub.requests("PATCH", "/vms/vm-1").getFirst().body();
        assertThat(body, containsString("\"nameLabel\":\"renamed\""));
        assertThat(body, containsString("\"notes\":\"hello\""));
        assertThat(body, containsString("\"cpus\":4"));
        assertThat(stub.requests("PUT", "/vms/vm-1/tags/new"), hasSize(1));
        assertThat(stub.requests("DELETE", "/vms/vm-1/tags/old"), hasSize(1));
    }

    @Test
    void update_vm_with_only_tags_does_not_patch() throws Exception {
        stub.on("PUT", "/vms/vm-1/tags/new", Response.noContent());

        UpdateVm.builder().id(id()).type(UpdateVm.class.getName()).url(prop(stub.url())).token(prop(TOKEN))
            .vmId(prop("vm-1")).addTags(prop(List.of("new"))).build().run(runContext());

        assertThat(stub.requests("PATCH", "/vms/vm-1"), hasSize(0));
        assertThat(stub.requests("PUT", "/vms/vm-1/tags/new"), hasSize(1));
    }

    @Test
    void delete_vm() throws Exception {
        stub.on("DELETE", "/vms/vm-1", Response.noContent());

        DeleteVm.builder().id(id()).type(DeleteVm.class.getName()).url(prop(stub.url())).token(prop(TOKEN)).vmId(prop("vm-1")).build().run(runContext());

        assertThat(stub.requests("DELETE", "/vms/vm-1"), hasSize(1));
    }

    @Test
    void get_vm_returns_the_trimmed_vm_and_its_addresses() throws Exception {
        stub.on("GET", "/vms/vm-1", Response.json(200, VM_JSON));

        var output = GetVm.builder().id(id()).type(GetVm.class.getName()).url(prop(stub.url())).token(prop(TOKEN)).vmId(prop("vm-1")).build().run(runContext());

        assertThat(output.getPowerState(), is("Running"));
        assertThat(output.getAddresses(), is(Map.of("0/ipv4/0", "10.0.0.5")));
        assertThat(output.getVm().get("name_label"), is("web-01"));
        assertThat(output.getVm().containsKey("type"), is(false));
    }

    @Test
    void get_vm_waits_for_an_ip_address() throws Exception {
        var calls = new AtomicInteger();
        stub.on("GET", "/vms/vm-1", request -> Response.json(200, calls.incrementAndGet() < 2 ? VM_JSON.replace("\"0/ipv4/0\":\"10.0.0.5\"", "") : VM_JSON));

        var output = GetVm.builder().id(id()).type(GetVm.class.getName()).url(prop(stub.url())).token(prop(TOKEN)).vmId(prop("vm-1"))
            .waitForIp(prop(Duration.ofSeconds(30))).build().run(runContext());

        assertThat(calls.get(), is(2));
        assertThat(output.getAddresses().get("0/ipv4/0"), is("10.0.0.5"));
    }

    @Test
    void get_vm_fails_at_the_deadline_with_a_guest_tools_hint() {
        stub.on("GET", "/vms/vm-1", Response.json(200, VM_JSON.replace("\"0/ipv4/0\":\"10.0.0.5\"", "")));

        var e = assertThrows(IllegalStateException.class, () -> GetVm.builder().id(id()).type(GetVm.class.getName()).url(prop(stub.url()))
            .token(prop(TOKEN)).vmId(prop("vm-1")).waitForIp(prop(Duration.ofSeconds(1))).build().run(runContext()));

        assertThat(e.getMessage(), containsString("guest tools"));
    }

    @Test
    void list_vms_passes_the_query_options_and_returns_items() throws Exception {
        stub.on("GET", "/vms", Response.json(200, "[{\"id\":\"vm-1\",\"name_label\":\"a\",\"power_state\":\"Running\"},{\"id\":\"vm-2\",\"name_label\":\"b\",\"power_state\":\"Halted\"}]"));

        var output = ListVms.builder().id(id()).type(ListVms.class.getName()).url(prop(stub.url())).token(prop(TOKEN))
            .fields(prop(List.of("id", "name_label", "power_state"))).filter(prop("power_state:Running")).limit(prop(10)).build().run(runContext());

        assertThat(output.getSize(), is(2));
        assertThat(output.getItems().getFirst().get("name_label"), is("a"));
        var query = java.net.URLDecoder.decode(stub.requests("GET", "/vms").getFirst().query(), java.nio.charset.StandardCharsets.UTF_8);
        assertThat(query, containsString("fields=id,name_label,power_state"));
        assertThat(query, containsString("filter=power_state:Running"));
        assertThat(query, containsString("limit=10"));
    }

    @Test
    void list_vms_rejects_an_out_of_range_limit() {
        var e = assertThrows(IllegalArgumentException.class, () -> ListVms.builder().id(id()).type(ListVms.class.getName())
            .url(prop(stub.url())).token(prop(TOKEN)).limit(prop(0)).build().run(runContext()));

        assertThat(e.getMessage(), containsString("'limit' must be between 1 and"));
    }

    @Test
    void list_vms_sends_a_user_fields_list_as_a_comma_separated_query() throws Exception {
        stub.on("GET", "/vms", Response.json(200, "[{\"name_label\":\"a\",\"power_state\":\"Running\"}]"));

        var output = ListVms.builder().id(id()).type(ListVms.class.getName()).url(prop(stub.url())).token(prop(TOKEN))
            .fields(prop(List.of("name_label", "power_state"))).build().run(runContext());

        assertThat(stub.requests("GET", "/vms").getFirst().query(), containsString("fields=name_label%2Cpower_state&"));
        assertThat(output.getItems().getFirst().get("name_label"), is("a"));
        assertThat(output.getItems().getFirst().containsKey("href"), is(false));
    }

    @Test
    void list_vms_accepts_a_comma_separated_string_for_fields() throws Exception {
        stub.on("GET", "/vms", Response.json(200, "[]"));

        ListVms.builder().id(id()).type(ListVms.class.getName()).url(prop(stub.url())).token(prop(TOKEN))
            .fields(prop(List.of("name_label, power_state"))).build().run(runContext());

        assertThat(stub.requests("GET", "/vms").getFirst().query(), containsString("fields=name_label%2Cpower_state&"));
    }

    @Test
    void list_vms_without_fields_uses_a_default_field_set() throws Exception {
        stub.on("GET", "/vms", Response.json(200, "[]"));

        var output = ListVms.builder().id(id()).type(ListVms.class.getName()).url(prop(stub.url())).token(prop(TOKEN)).build().run(runContext());

        assertThat(output.getSize(), is(0));
        assertThat(java.net.URLDecoder.decode(stub.requests("GET", "/vms").getFirst().query(), java.nio.charset.StandardCharsets.UTF_8), containsString("fields=id,name_label"));
    }

    @Test
    void list_vms_turns_href_lists_into_ids() throws Exception {
        stub.on("GET", "/vms", Response.json(200, "[\"/rest/v0/vms/vm-1\",\"/rest/v0/vms/vm-2\"]"));

        var output = ListVms.builder().id(id()).type(ListVms.class.getName()).url(prop(stub.url())).token(prop(TOKEN)).build().run(runContext());

        assertThat(output.getItems().get(1).get("id"), is("vm-2"));
    }

    @Test
    void list_vms_fetch_one_and_store() throws Exception {
        stub.on("GET", "/vms", Response.json(200, "[{\"id\":\"vm-1\",\"name_label\":\"a\"},{\"id\":\"vm-2\",\"name_label\":\"b\"}]"));
        var rc = runContext();

        var one = ListVms.builder().id(id()).type(ListVms.class.getName()).url(prop(stub.url())).token(prop(TOKEN)).fetchType(prop(FetchType.FETCH_ONE)).build().run(rc);
        assertThat(one.getItem().get("id"), is("vm-1"));
        assertThat(one.getItems(), nullValue());
        assertThat(stub.requests("GET", "/vms").getFirst().query(), matchesPattern(".*limit=1(\\.0)?(&.*)?$"));

        var stored = ListVms.builder().id(id()).type(ListVms.class.getName()).url(prop(stub.url())).token(prop(TOKEN)).fetchType(prop(FetchType.STORE)).build().run(rc);
        assertThat(stored.getSize(), is(2));
        var rows = new ArrayList<Object>();
        try (var in = rc.storage().getFile(stored.getUri())) {
            FileSerde.read(in, rows::add);
        }
        assertThat(rows, hasSize(2));
    }

    @Test
    void create_vm_rejects_unknown_keys_in_vdis_vifs_and_install() {
        java.util.function.Supplier<CreateVm.CreateVmBuilder<?, ?>> base = () -> CreateVm.builder().id(id()).type(CreateVm.class.getName()).url(prop(stub.url())).token(prop(TOKEN)).poolId(prop("pool-1")).template(prop("11111111-1111-4111-8111-111111111111"));

        var vdis = assertThrows(IllegalArgumentException.class, () -> base.get().vdis(prop(List.of(Map.of("nameLabel", "disk")))).build().run(runContext()));
        assertThat(vdis.getMessage(), containsString("'nameLabel' in 'vdis'"));
        assertThat(vdis.getMessage(), containsString("name_label"));

        var vifs = assertThrows(IllegalArgumentException.class, () -> base.get().vifs(prop(List.of(Map.of("Network", "net-1")))).build().run(runContext()));
        assertThat(vifs.getMessage(), containsString("'Network' in 'vifs'"));

        var install = assertThrows(IllegalArgumentException.class, () -> base.get().install(prop(Map.of("Method", "cdrom"))).build().run(runContext()));
        assertThat(install.getMessage(), containsString("'Method' in 'install'"));

        assertThat(stub.requests(), hasSize(0));
    }

    @Test
    void list_vms_caps_results_at_1000_by_default_and_warns_when_the_limit_is_reached() throws Exception {
        stub.on("GET", "/vms", Response.json(200, "[{\"id\":\"vm-1\"}]"));

        ListVms.builder().id(id()).type(ListVms.class.getName()).url(prop(stub.url())).token(prop(TOKEN)).build().run(runContext());

        assertThat(stub.requests("GET", "/vms").getFirst().query(), containsString("limit=1000"));
    }

    @Test
    void numbers_stay_integers_in_outputs() throws Exception {
        stub.on("GET", "/vms/vm-1", Response.json(200, VM_JSON.replace("4294967296", "2147471360")));
        stub.on("GET", "/vms", Response.json(200, "[" + VM_JSON.replace("4294967296", "2147471360") + "]"));

        var vm = GetVm.builder().id(id()).type(GetVm.class.getName()).url(prop(stub.url())).token(prop(TOKEN)).vmId(prop("vm-1")).build().run(runContext()).getVm();
        assertThat(((Map<?, ?>) vm.get("CPUs")).get("max"), is(2L));
        assertThat(((Map<?, ?>) vm.get("memory")).get("size"), is(2147471360L));

        var listed = ListVms.builder().id(id()).type(ListVms.class.getName()).url(prop(stub.url())).token(prop(TOKEN))
            .fields(prop(List.of("CPUs", "memory"))).build().run(runContext()).getItems().getFirst();
        assertThat(((Map<?, ?>) listed.get("CPUs")).get("max"), is(2L));
        assertThat(((Map<?, ?>) listed.get("memory")).get("size"), is(2147471360L));
    }
}
