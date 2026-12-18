package io.kestra.plugin.xcpng.vm;

import io.kestra.plugin.xcpng.AbstractXoStubTest;
import io.kestra.plugin.xcpng.XoStubServer.Response;
import io.kestra.plugin.xcpng.snapshot.ListVmSnapshots;
import io.kestra.plugin.xcpng.template.ListTemplates;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;

/**
 * Serves the same fixture files the xo-api-sim container loads, with {@code fields=*}, so the full
 * object shape (nested CPUs, memory, other, $-prefixed keys) goes through the SDK models.
 */
class SimShapedResponsesTest extends AbstractXoStubTest {
    private static String fixture(String name) throws Exception {
        try (var in = SimShapedResponsesTest.class.getResourceAsStream("/xo-sim-fixtures/" + name)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    void list_vms_with_all_fields() throws Exception {
        stub.on("GET", "/vms", Response.json(200, fixture("vms.json")));

        var output = ListVms.builder().id(id()).type(ListVms.class.getName()).url(prop(stub.url())).token(prop(TOKEN))
            .fields(prop(java.util.List.of("*"))).build().run(runContext());

        assertThat(output.getSize(), is(2));
        assertThat(output.getItems().getFirst().get("name_label"), is("web-01"));
        assertThat(output.getItems().getFirst().get("power_state"), is("Running"));
        assertThat(output.getItems().getFirst().get("CPUs"), notNullValue());
    }

    @Test
    void list_snapshots_and_templates_with_all_fields() throws Exception {
        stub.on("GET", "/vm-snapshots", Response.json(200, fixture("vm-snapshots.json")))
            .on("GET", "/vm-templates", Response.json(200, fixture("vm-templates.json")));

        var snapshots = ListVmSnapshots.builder().id(id()).type(ListVmSnapshots.class.getName()).url(prop(stub.url())).token(prop(TOKEN))
            .fields(prop(java.util.List.of("*"))).build().run(runContext());
        var templates = ListTemplates.builder().id(id()).type(ListTemplates.class.getName()).url(prop(stub.url())).token(prop(TOKEN))
            .fields(prop(java.util.List.of("*"))).build().run(runContext());

        assertThat(snapshots.getItems().getFirst().get("name_label"), is("web-01-snap"));
        assertThat(templates.getSize(), is(2));
    }
}
