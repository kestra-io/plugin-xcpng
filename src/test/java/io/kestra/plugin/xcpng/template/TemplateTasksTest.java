package io.kestra.plugin.xcpng.template;

import io.kestra.plugin.xcpng.AbstractXoStubTest;
import io.kestra.plugin.xcpng.XoStubServer.Response;
import org.junit.jupiter.api.Test;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertThrows;

class TemplateTasksTest extends AbstractXoStubTest {
    @Test
    void list_templates_asks_for_the_uuid_by_default() throws Exception {
        stub.on("GET", "/vm-templates", Response.json(200, "[]"));

        ListTemplates.builder().id(id()).type(ListTemplates.class.getName()).url(prop(stub.url())).token(prop(TOKEN)).build().run(runContext());

        assertThat(java.net.URLDecoder.decode(stub.requests("GET", "/vm-templates").getFirst().query(), java.nio.charset.StandardCharsets.UTF_8), containsString("fields=id,uuid,"));
    }

    @Test
    void list_templates() throws Exception {
        stub.on("GET", "/vm-templates", Response.json(200, "[{\"id\":\"tpl-1\",\"name_label\":\"Debian 12\",\"isDefaultTemplate\":true}]"));

        var output = ListTemplates.builder().id(id()).type(ListTemplates.class.getName()).url(prop(stub.url())).token(prop(TOKEN)).build().run(runContext());

        assertThat(output.getSize(), is(1));
        assertThat(output.getItems().getFirst().get("name_label"), is("Debian 12"));
    }

    @Test
    void delete_template() throws Exception {
        stub.on("DELETE", "/vm-templates/tpl-1", Response.noContent());

        DeleteTemplate.builder().id(id()).type(DeleteTemplate.class.getName()).url(prop(stub.url())).token(prop(TOKEN)).templateId(prop("tpl-1")).build().run(runContext());

        assertThat(stub.requests("DELETE", "/vm-templates/tpl-1"), hasSize(1));
    }

    @Test
    void deleting_a_default_template_surfaces_the_conflict() {
        stub.on("DELETE", "/vm-templates/tpl-1", Response.json(409, "{\"error\":\"default template\"}"));

        var e = assertThrows(IllegalStateException.class, () -> DeleteTemplate.builder().id(id()).type(DeleteTemplate.class.getName())
            .url(prop(stub.url())).token(prop(TOKEN)).templateId(prop("tpl-1")).build().run(runContext()));

        assertThat(e.getMessage(), containsString("HTTP 409"));
    }
}
