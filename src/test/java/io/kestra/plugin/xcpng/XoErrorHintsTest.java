package io.kestra.plugin.xcpng;

import io.kestra.core.models.property.Property;
import io.kestra.core.serializers.JacksonMapper;
import io.kestra.plugin.xcpng.XoStubServer.Response;
import io.kestra.plugin.xcpng.backup.ListBackupArchives;
import io.kestra.plugin.xcpng.vm.ListVms;
import io.kestra.plugin.xcpng.vm.Trigger;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertThrows;

class XoErrorHintsTest extends AbstractXoStubTest {
    // what a flow's `fields: id,name` becomes once parsed
    @SuppressWarnings("unchecked")
    private static <T> Property<List<T>> scalar(String value) {
        try {
            return JacksonMapper.ofJson().readValue(JacksonMapper.ofJson().writeValueAsString(value), Property.class);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private ListVms.ListVmsBuilder<?, ?> listVms() {
        return ListVms.builder().id(id()).type(ListVms.class.getName()).url(prop(stub.url())).token(prop(TOKEN));
    }

    @Test
    void fields_given_as_a_comma_string_fail_with_the_expected_syntax() {
        var e = assertThrows(IllegalArgumentException.class, () -> listVms().fields(scalar("id,name,mode")).build().run(runContext()));

        assertThat(e.getMessage(), containsString("`fields` must be a list"));
        assertThat(e.getMessage(), containsString("fields: [a, b]"));
        assertThat(e.getMessage(), containsString("id,name,mode"));
        assertThat(stub.requests(), empty());
    }

    @Test
    void a_single_string_repository_fails_with_the_expected_syntax() {
        var e = assertThrows(IllegalArgumentException.class, () -> ListBackupArchives.builder().id(id()).type(ListBackupArchives.class.getName())
            .url(prop(stub.url())).token(prop(TOKEN)).backupRepository(scalar("7ac3c3a6-3f6a")).build().run(runContext()));

        assertThat(e.getMessage(), containsString("`backupRepository` must be a list"));
    }

    @Test
    void a_trigger_with_scalar_fields_fails_with_the_expected_syntax() {
        var trigger = Trigger.builder().id(id()).type(Trigger.class.getName()).url(prop(stub.url())).token(prop(TOKEN)).fields(scalar("id,name_label")).build();
        var mock = io.kestra.core.utils.TestsUtils.mockTrigger(runContextFactory, trigger);

        var e = assertThrows(IllegalArgumentException.class, () -> trigger.eval(mock.getKey(), mock.getValue().context()));

        assertThat(e.getMessage(), containsString("`fields` must be a list"));
    }

    @Test
    void a_real_list_still_works() throws Exception {
        stub.on("GET", "/vms", Response.json(200, "[]"));

        assertThat(listVms().fields(prop(List.of("id", "name_label"))).build().run(runContext()).getSize(), org.hamcrest.Matchers.is(0));
    }

    @Test
    void a_redirect_on_a_one_shot_call_points_at_the_url() {
        stub.on("GET", "/vms", new Response(302, "", Map.of("Location", "https://xo.example.org/rest/v0/vms")));

        var e = assertThrows(IllegalStateException.class, () -> listVms().build().run(runContext()));

        assertThat(e.getMessage(), containsString("HTTP 302"));
        assertThat(e.getMessage(), containsString("check the 'url' (scheme and host)"));
        assertThat(e.getMessage(), containsString("https://xo.example.org/rest/v0/vms"));
    }

    @Test
    void a_501_says_the_endpoint_is_not_implemented() {
        stub.on("GET", "/vms", Response.json(501, "{\"error\":\"not implemented\"}"));

        var e = assertThrows(IllegalStateException.class, () -> listVms().build().run(runContext()));

        assertThat(e.getMessage(), containsString("HTTP 501"));
        assertThat(e.getMessage(), containsString("does not implement this endpoint"));
        assertThat(e.getMessage(), containsString("Xen Orchestra is 6.11.0 or later"));
        assertThat(e.getMessage(), not(containsString("internal error")));
        assertThat(e.getMessage(), not(containsString("`filter`")));
    }

    @Test
    void a_404_names_the_minimum_xen_orchestra_version() {
        stub.on("GET", "/vms", Response.json(404, "{\"error\":\"no such route\"}"));

        var e = assertThrows(IllegalStateException.class, () -> listVms().build().run(runContext()));

        assertThat(e.getMessage(), containsString("HTTP 404"));
        assertThat(e.getMessage(), containsString("Xen Orchestra is 6.11.0 or later"));
        assertThat(e.getMessage(), not(containsString("recent enough")));
    }

    @Test
    void a_500_with_a_filter_hints_at_the_filter_syntax_and_keeps_credentials_out() {
        stub.on("GET", "/vms", Response.json(500, "{\"error\":\"internal error\"}"));

        var e = assertThrows(IllegalStateException.class, () -> listVms().filter(prop("name:a | name:b")).build().run(runContext()));

        assertThat(e.getMessage(), containsString("HTTP 500"));
        assertThat(e.getMessage(), containsString("check its syntax"));
        assertThat(e.getMessage(), containsString("|(a b)"));
        assertThat(e.getMessage(), not(containsString(TOKEN)));
    }

    @Test
    void a_400_with_a_filter_hints_at_the_filter_syntax() {
        stub.on("GET", "/vms", Response.json(400, "{\"error\":\"bad filter\"}"));

        var e = assertThrows(IllegalStateException.class, () -> listVms().filter(prop("(")).build().run(runContext()));

        assertThat(e.getMessage(), containsString("check its syntax"));
    }

    @Test
    void a_500_without_a_filter_has_no_filter_hint() {
        stub.on("GET", "/vms", Response.json(500, "{\"error\":\"boom\"}"));

        var e = assertThrows(IllegalStateException.class, () -> listVms().build().run(runContext()));

        assertThat(e.getMessage(), not(containsString("`filter`")));
    }

    @Test
    void a_scalar_list_property_error_carries_no_jackson_cause() {
        var e = assertThrows(IllegalArgumentException.class, () -> listVms().fields(scalar("id,name")).build().run(runContext()));

        assertThat(e.getCause(), org.hamcrest.Matchers.nullValue());
        assertThat(e.getMessage(), not(containsString("Jackson")));
    }

    @Test
    void scalar_vdis_get_the_clear_list_message() {
        var e = assertThrows(IllegalArgumentException.class, () -> io.kestra.plugin.xcpng.vm.CreateVm.builder().id(id()).type(io.kestra.plugin.xcpng.vm.CreateVm.class.getName())
            .url(prop(stub.url())).token(prop(TOKEN)).poolId(prop("pool-1")).template(prop("11111111-1111-4111-8111-111111111111")).vdis(scalar("size")).build().run(runContext()));

        assertThat(e.getMessage(), containsString("`vdis` must be a list"));
    }

    @Test
    void list_errors_name_the_collection() {
        stub.on("GET", "/vms", Response.json(403, "{\"error\":\"no\"}"))
            .on("GET", "/backup-logs", Response.json(403, "{\"error\":\"no\"}"))
            .on("GET", "/backup-jobs", Response.json(403, "{\"error\":\"no\"}"))
            .on("GET", "/vm-templates", Response.json(403, "{\"error\":\"no\"}"))
            .on("GET", "/vm-snapshots", Response.json(403, "{\"error\":\"no\"}"));

        assertThat(assertThrows(IllegalStateException.class, () -> listVms().build().run(runContext())).getMessage(), containsString("call 'list /vms' failed"));
        assertThat(assertThrows(IllegalStateException.class, () -> io.kestra.plugin.xcpng.backup.GetBackupLogs.builder().id(id()).type("x").url(prop(stub.url())).token(prop(TOKEN)).build().run(runContext())).getMessage(), containsString("call 'list /backup-logs' failed"));
        assertThat(assertThrows(IllegalStateException.class, () -> io.kestra.plugin.xcpng.backup.ListBackupJobs.builder().id(id()).type("x").url(prop(stub.url())).token(prop(TOKEN)).build().run(runContext())).getMessage(), containsString("call 'list /backup-jobs' failed"));
        assertThat(assertThrows(IllegalStateException.class, () -> io.kestra.plugin.xcpng.template.ListTemplates.builder().id(id()).type("x").url(prop(stub.url())).token(prop(TOKEN)).build().run(runContext())).getMessage(), containsString("call 'list /vm-templates' failed"));
        assertThat(assertThrows(IllegalStateException.class, () -> io.kestra.plugin.xcpng.snapshot.ListVmSnapshots.builder().id(id()).type("x").url(prop(stub.url())).token(prop(TOKEN)).build().run(runContext())).getMessage(), containsString("call 'list /vm-snapshots' failed"));
    }

    @Test
    void the_trigger_names_the_collection_in_its_errors() {
        stub.on("GET", "/vms", Response.json(403, "{\"error\":\"no\"}"));
        var trigger = Trigger.builder().id(id()).type(Trigger.class.getName()).url(prop(stub.url())).token(prop(TOKEN)).build();
        var mock = io.kestra.core.utils.TestsUtils.mockTrigger(runContextFactory, trigger);

        var e = assertThrows(IllegalStateException.class, () -> trigger.eval(mock.getKey(), mock.getValue().context()));

        assertThat(e.getMessage(), containsString("call 'list /vms' failed"));
    }

    @Test
    void a_refused_evacuation_keeps_the_xo_message_and_says_what_to_do() {
        var message = "CANNOT_EVACUATE_HOST(NO_HOSTS_AVAILABLE,OpaqueRef:1)";

        var hinted = XoErrors.withXapiHint(message);

        assertThat(hinted, startsWith(message));
        assertThat(hinted, containsString("single-host pool or VMs on local storage"));
        assertThat(hinted, containsString("`evacuate: false`"));
        assertThat(hinted, containsString("at least 2 hosts with shared storage"));
    }

    @Test
    void an_evacuation_error_that_nests_a_vm_error_keeps_the_evacuation_hint() {
        var message = "CANNOT_EVACUATE_HOST(VM_LACKS_FEATURE,OpaqueRef:1)";

        var hinted = XoErrors.withXapiHint(message);

        assertThat(hinted, startsWith(message));
        assertThat(hinted, containsString("cannot be moved off their host"));
        assertThat(hinted, containsString("guest tools (PV drivers)"));
        assertThat(hinted, not(containsString("`force: true`")));
    }

    @Test
    void a_plain_vm_lacks_feature_keeps_the_guest_tools_hint() {
        var hinted = XoErrors.withXapiHint("VM_LACKS_FEATURE(OpaqueRef:1)");

        assertThat(hinted, containsString("wait for the guest to finish booting"));
        assertThat(hinted, containsString("`force: true`"));
    }

    @Test
    void no_hosts_available_says_what_to_do_in_an_xo_answer() {
        stub.on("GET", "/vms", Response.json(500, "{\"message\":\"NO_HOSTS_AVAILABLE(OpaqueRef:1)\"}"));

        var e = assertThrows(IllegalStateException.class, () -> listVms().build().run(runContext()));

        assertThat(e.getMessage(), containsString("NO_HOSTS_AVAILABLE(OpaqueRef:1)"));
        assertThat(e.getMessage(), containsString("no host can take the VM"));
        assertThat(e.getMessage(), containsString("`evacuate: false`"));
    }

    private static final Pattern EXAMPLE = Pattern.compile("code = \"\"\"\\n(.*?)\"\"\"", Pattern.DOTALL);
    private static final Set<String> LIST_PROPERTIES = Set.of("fields", "backupRepository", "addTags", "removeTags", "eventType", "tags", "vdis", "vifs");

    @Test
    void every_example_passes_list_properties_as_lists() throws IOException {
        var checked = 0;
        try (var files = Files.walk(Path.of("src/main/java"))) {
            for (var file : files.filter(path -> path.toString().endsWith(".java")).toList()) {
                var matcher = EXAMPLE.matcher(Files.readString(file));
                while (matcher.find()) {
                    var yaml = matcher.group(1).lines().map(line -> line.startsWith("                ") ? line.substring(16) : line).collect(Collectors.joining("\n"));
                    checked++;
                    assertThat(file + " has a scalar list property", scalarListProperties(JacksonMapper.ofYaml().readValue(yaml, Object.class)), empty());
                }
            }
        }
        assertThat(checked, org.hamcrest.Matchers.greaterThan(20));
    }

    private static List<String> scalarListProperties(Object node) {
        var found = new java.util.ArrayList<String>();
        if (node instanceof Map<?, ?> map) {
            map.forEach((key, value) -> {
                if (LIST_PROPERTIES.contains(String.valueOf(key)) && !(value instanceof List) && map.containsKey("type")) {
                    found.add(key + "=" + value);
                }
                found.addAll(scalarListProperties(value));
            });
        } else if (node instanceof List<?> list) {
            list.forEach(item -> found.addAll(scalarListProperties(item)));
        }
        return found;
    }
}
