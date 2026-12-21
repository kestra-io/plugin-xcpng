package io.kestra.plugin.xcpng;

import io.kestra.core.junit.annotations.KestraTest;
import io.kestra.core.models.property.Property;
import io.kestra.core.runners.RunContextFactory;
import io.kestra.core.utils.IdUtils;
import io.kestra.plugin.xcpng.host.ListHosts;
import io.kestra.plugin.xcpng.pool.ListPools;
import io.kestra.plugin.xcpng.snapshot.CreateVmSnapshot;
import io.kestra.plugin.xcpng.snapshot.ListVmSnapshots;
import io.kestra.plugin.xcpng.template.ListTemplates;
import io.kestra.plugin.xcpng.vm.GetVm;
import io.kestra.plugin.xcpng.vm.ListVms;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.Map;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Runs against the Vates xo-api-sim simulator started by {@code .github/setup-unit.sh} (port 3001).
 * It serves the fixtures in {@code src/test/resources/xo-sim-fixtures}: the image's built-in set has no VM or snapshot.
 * The simulator image is amd64 only: off CI, the suite is skipped when nothing listens on the port.
 */
@KestraTest
class XoSimTest {
    private static final String SIM_URL = "http://127.0.0.1:3001";

    @Inject
    private RunContextFactory runContextFactory;

    @BeforeAll
    static void simulatorIsUp() {
        var reachable = false;
        try (var socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", 3001), 500);
            reachable = true;
        } catch (Exception ignored) {
            // handled below
        }
        // on CI a missing simulator must fail the build instead of silently skipping the suite
        assumeTrue(reachable || "true".equals(System.getenv("CI")), "xo-api-sim is not running, start it with .github/setup-unit.sh");
    }

    @Test
    void list_vms() throws Exception {
        var output = ListVms.builder().id(IdUtils.create()).type(ListVms.class.getName())
            .url(Property.ofValue(SIM_URL)).token(Property.ofValue("any")).build()
            .run(runContextFactory.of(Map.of()));

        assertThat(output.getSize(), is(2));
        assertThat(output.getItems().stream().map(item -> item.get("name_label")).toList(), containsInAnyOrder("web-01", "db-01"));
    }

    @Test
    void list_vms_with_a_fields_list_returns_only_those_keys() throws Exception {
        var output = ListVms.builder().id(IdUtils.create()).type(ListVms.class.getName())
            .url(Property.ofValue(SIM_URL)).token(Property.ofValue("any")).fields(Property.ofValue(java.util.List.of("name_label", "power_state"))).build()
            .run(runContextFactory.of(Map.of()));

        assertThat(output.getSize(), is(2));
        var web = output.getItems().stream().filter(item -> "web-01".equals(item.get("name_label"))).findFirst().orElseThrow();
        assertThat(web.get("power_state"), notNullValue());
        assertThat(web.keySet(), containsInAnyOrder("name_label", "power_state"));
    }

    @Test
    void get_a_listed_vm() throws Exception {
        var rc = runContextFactory.of(Map.of());
        var list = ListVms.builder().id(IdUtils.create()).type(ListVms.class.getName())
            .url(Property.ofValue(SIM_URL)).token(Property.ofValue("any")).build().run(rc);
        var vmId = list.getItems().getFirst().get("id").toString();

        var output = GetVm.builder().id(IdUtils.create()).type(GetVm.class.getName())
            .url(Property.ofValue(SIM_URL)).token(Property.ofValue("any")).vmId(Property.ofValue(vmId)).build().run(rc);

        assertThat(output.getVm().get("id"), is(vmId));
        assertThat(output.getPowerState(), notNullValue());
    }

    @Test
    void create_snapshot_returns_the_task_id_from_the_body() throws Exception {
        var output = CreateVmSnapshot.builder().id(IdUtils.create()).type(CreateVmSnapshot.class.getName())
            .url(Property.ofValue(SIM_URL)).token(Property.ofValue("any"))
            .vmId(Property.ofValue("11111111-1111-4111-8111-111111111111")).nameLabel(Property.ofValue("from-kestra"))
            .waitForCompletion(Property.ofValue(false)).build().run(runContextFactory.of(Map.of()));

        assertThat(output.getTaskId(), notNullValue());
        assertThat(output.getStatus(), is("pending"));
    }

    @Test
    void list_templates() throws Exception {
        var output = ListTemplates.builder().id(IdUtils.create()).type(ListTemplates.class.getName())
            .url(Property.ofValue(SIM_URL)).token(Property.ofValue("any")).build()
            .run(runContextFactory.of(Map.of()));

        assertThat(output.getSize(), is(2));
        assertThat(output.getItems().getFirst().get("name_label").toString(), containsString("Debian 12"));
    }

    @Test
    void list_snapshots() throws Exception {
        var output = ListVmSnapshots.builder().id(IdUtils.create()).type(ListVmSnapshots.class.getName())
            .url(Property.ofValue(SIM_URL)).token(Property.ofValue("any")).build()
            .run(runContextFactory.of(Map.of()));

        assertThat(output.getSize(), is(1));
        assertThat(output.getItems().getFirst().get("name_label"), is("web-01-snap"));
    }

    @Test
    void list_pools() throws Exception {
        var output = ListPools.builder().id(IdUtils.create()).type(ListPools.class.getName())
            .url(Property.ofValue(SIM_URL)).token(Property.ofValue("any")).build()
            .run(runContextFactory.of(Map.of()));

        assertThat(output.getSize(), is(2));
        assertThat(output.getItems().stream().map(item -> item.get("name_label")).toList(), containsInAnyOrder("pool-01", "pool-02"));
        assertThat(output.getItems().getFirst().keySet(), containsInAnyOrder("id", "name_label", "name_description", "master", "HA_enabled"));
    }

    @Test
    void list_hosts_filtered_on_the_server() throws Exception {
        var all = ListHosts.builder().id(IdUtils.create()).type(ListHosts.class.getName())
            .url(Property.ofValue(SIM_URL)).token(Property.ofValue("any")).build()
            .run(runContextFactory.of(Map.of()));
        var one = ListHosts.builder().id(IdUtils.create()).type(ListHosts.class.getName())
            .url(Property.ofValue(SIM_URL)).token(Property.ofValue("any")).filter(Property.ofValue("name_label:node-02")).build()
            .run(runContextFactory.of(Map.of()));

        assertThat(all.getSize(), is(2));
        assertThat(all.getItems().getFirst().get("enabled"), is(true));
        assertThat(one.getItems().stream().map(item -> item.get("name_label")).toList(), containsInAnyOrder("node-02"));
    }
}
