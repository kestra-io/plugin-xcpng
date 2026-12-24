package io.kestra.plugin.xcpng.pool;

import io.kestra.core.models.tasks.common.FetchType;
import io.kestra.core.serializers.FileSerde;
import io.kestra.plugin.xcpng.AbstractXoStubTest;
import io.kestra.plugin.xcpng.XoStubServer.Response;
import org.junit.jupiter.api.Test;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.anyOf;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PoolTasksTest extends AbstractXoStubTest {
    private static final String POOL = "6e0c5f16-923f-2971-a07d-ad1486f67309";

    private ListPools.ListPoolsBuilder<?, ?> listPools() {
        return ListPools.builder().id(id()).type(ListPools.class.getName()).url(prop(stub.url())).token(prop(TOKEN));
    }

    private GetMissingPatches.GetMissingPatchesBuilder<?, ?> missingPatches() {
        return GetMissingPatches.builder().id(id()).type(GetMissingPatches.class.getName()).url(prop(stub.url())).token(prop(TOKEN)).poolId(prop(POOL));
    }

    private RollingUpdate.RollingUpdateBuilder<?, ?> rollingUpdate() {
        return RollingUpdate.builder().id(id()).type(RollingUpdate.class.getName()).url(prop(stub.url())).token(prop(TOKEN)).poolId(prop(POOL));
    }

    @Test
    void list_pools_returns_the_pools_with_the_default_fields() throws Exception {
        stub.on("GET", "/pools", Response.json(200, "[{\"id\":\"" + POOL + "\",\"name_label\":\"pool-01\",\"master\":\"host-1\",\"HA_enabled\":false,\"some_xo_only_field\":{\"a\":1}}]"));

        var output = listPools().build().run(runContext());

        assertThat(output.getSize(), is(1));
        assertThat(output.getItems().getFirst().get("name_label"), is("pool-01"));
        assertThat(output.getItems().getFirst().get("some_xo_only_field"), is(java.util.Map.of("a", 1)));
        var query = URLDecoder.decode(stub.requests("GET", "/pools").getFirst().query(), StandardCharsets.UTF_8);
        assertThat(query, containsString("fields=id,name_label,name_description,master,HA_enabled"));
    }

    @Test
    void list_pools_passes_the_filter_the_limit_and_the_fetch_type() throws Exception {
        stub.on("GET", "/pools", Response.json(200, "[{\"id\":\"p1\",\"name_label\":\"a\"},{\"id\":\"p2\",\"name_label\":\"b\"}]"));

        var output = listPools().filter(prop("HA_enabled:true")).limit(prop(5)).fetchType(prop(FetchType.FETCH_ONE)).fields(prop(List.of("id", "name_label"))).build().run(runContext());

        assertThat(output.getItem().get("id"), is("p1"));
        assertThat(output.getItems(), nullValue());
        var query = URLDecoder.decode(stub.requests("GET", "/pools").getFirst().query(), StandardCharsets.UTF_8);
        assertThat(query, containsString("filter=HA_enabled:true"));
        assertThat(query, containsString("limit=1"));
    }

    @Test
    void list_pools_explains_a_403_and_a_404() {
        stub.on("GET", "/pools", Response.json(403, "{\"error\":\"forbidden\"}"));
        var forbidden = assertThrows(IllegalStateException.class, () -> listPools().build().run(runContext()));
        assertThat(forbidden.getMessage(), containsString("HTTP 403"));
        assertThat(forbidden.getMessage(), containsString("ACLs"));

        stub.on("GET", "/pools", Response.json(404, "{\"error\":\"not found\"}"));
        var missing = assertThrows(IllegalStateException.class, () -> listPools().build().run(runContext()));
        assertThat(missing.getMessage(), containsString("HTTP 404"));
        assertThat(missing.getMessage(), containsString("6.11.0"));
    }

    @Test
    void missing_patches_are_returned_as_xo_reports_them() throws Exception {
        stub.on("GET", "/pools/" + POOL + "/missing_patches", Response.json(200,
            "[{\"name\":\"libsmbclient\",\"version\":\"4.10.16\",\"release\":\"25.el7_9\",\"size\":149400,\"description\":\"The SMB client library\",\"changelog\":{\"date\":1690286400,\"author\":\"a\",\"description\":\"fix\"}},"
                + "{\"name\":\"openssh\",\"version\":\"7.4p1\",\"release\":\"23.3.2.xcpng8.2\",\"size\":429044,\"description\":\"ssh\"}]"));

        var output = missingPatches().build().run(runContext());

        assertThat(output.getSize(), is(2));
        assertThat(output.getPatches().getFirst().get("name"), is("libsmbclient"));
        assertThat(output.getPatches().getFirst().get("size"), is(149400));
        assertThat(((java.util.Map<?, ?>) output.getPatches().getFirst().get("changelog")).get("date"), is(1690286400));
        assertThat(output.getPatches().get(1).get("release"), is("23.3.2.xcpng8.2"));
    }

    @Test
    void an_up_to_date_pool_has_no_missing_patch() throws Exception {
        stub.on("GET", "/pools/" + POOL + "/missing_patches", Response.json(200, "[]"));

        var output = missingPatches().build().run(runContext());

        assertThat(output.getSize(), is(0));
        assertThat(output.getPatches(), empty());
    }

    private static final String TWO_PATCHES = "[{\"name\":\"openssl\",\"version\":\"1.1\"},{\"name\":\"openssh\",\"version\":\"7.4p1\"}]";

    @Test
    void missing_patches_fetch_one_returns_the_first_patch_and_the_full_count() throws Exception {
        stub.on("GET", "/pools/" + POOL + "/missing_patches", Response.json(200, TWO_PATCHES));

        var output = missingPatches().fetchType(prop(FetchType.FETCH_ONE)).build().run(runContext());

        assertThat(output.getPatch().get("name"), is("openssl"));
        assertThat(output.getPatches(), nullValue());
        assertThat(output.getUri(), nullValue());
        assertThat(output.getSize(), is(2));
    }

    @Test
    void missing_patches_fetch_one_of_an_up_to_date_pool_is_empty() throws Exception {
        stub.on("GET", "/pools/" + POOL + "/missing_patches", Response.json(200, "[]"));

        var output = missingPatches().fetchType(prop(FetchType.FETCH_ONE)).build().run(runContext());

        assertThat(output.getPatch(), nullValue());
        assertThat(output.getSize(), is(0));
    }

    @Test
    void missing_patches_can_be_stored() throws Exception {
        stub.on("GET", "/pools/" + POOL + "/missing_patches", Response.json(200, TWO_PATCHES));
        var runContext = runContext();

        var output = missingPatches().fetchType(prop(FetchType.STORE)).build().run(runContext);

        assertThat(output.getPatches(), nullValue());
        assertThat(output.getSize(), is(2));
        var stored = new ArrayList<Object>();
        try (var in = runContext.storage().getFile(output.getUri())) {
            FileSerde.read(in, patch -> stored.add(((Map<?, ?>) patch).get("name")));
        }
        assertThat(stored, contains("openssl", "openssh"));
    }

    @Test
    void missing_patches_fetch_type_none_only_counts() throws Exception {
        stub.on("GET", "/pools/" + POOL + "/missing_patches", Response.json(200, TWO_PATCHES));

        var output = missingPatches().fetchType(prop(FetchType.NONE)).build().run(runContext());

        assertThat(output.getSize(), is(2));
        assertThat(output.getPatches(), nullValue());
        assertThat(output.getPatch(), nullValue());
        assertThat(output.getUri(), nullValue());
    }

    @Test
    void missing_patches_explain_an_unknown_pool_and_a_refusal() {
        stub.on("GET", "/pools/" + POOL + "/missing_patches", Response.json(404, "{\"error\":\"no such pool\"}"));
        var missing = assertThrows(IllegalStateException.class, () -> missingPatches().build().run(runContext()));
        assertThat(missing.getMessage(), containsString("get the missing patches of pool " + POOL));
        assertThat(missing.getMessage(), containsString("HTTP 404"));

        stub.on("GET", "/pools/" + POOL + "/missing_patches", Response.json(403, "{\"error\":\"forbidden\"}"));
        var forbidden = assertThrows(IllegalStateException.class, () -> missingPatches().build().run(runContext()));
        assertThat(forbidden.getMessage(), containsString("ACLs"));
    }

    @Test
    void missing_patches_reject_an_answer_that_is_not_a_list() {
        stub.on("GET", "/pools/" + POOL + "/missing_patches", Response.json(200, "{\"error\":\"surprise\"}"));

        var e = assertThrows(IllegalStateException.class, () -> missingPatches().build().run(runContext()));

        assertThat(e.getMessage(), containsString("expected a JSON list"));
    }

    @Test
    void rolling_update_waits_for_the_xo_task_and_posts_without_a_body() throws Exception {
        stub.on("POST", "/pools/" + POOL + "/actions/rolling_update", Response.accepted("t-roll"))
            .on("GET", "/tasks/t-roll", Response.json(200, taskJson("t-roll", "success", "null")));

        var output = rollingUpdate().build().run(runContext());

        assertThat(output.getTaskId(), is("t-roll"));
        assertThat(output.getStatus(), is("success"));
        assertThat(stub.requests("POST", "/pools/" + POOL + "/actions/rolling_update").getFirst().body(), is(""));
    }

    @Test
    void rolling_update_reads_the_task_id_from_the_location_alone() throws Exception {
        stub.on("POST", "/pools/" + POOL + "/actions/rolling_update", new Response(202, "", java.util.Map.of("Location", "/rest/v0/tasks/t-roll")))
            .on("GET", "/tasks/t-roll", Response.json(200, taskJson("t-roll", "success", "null")));

        assertThat(rollingUpdate().build().run(runContext()).getTaskId(), is("t-roll"));
    }

    @Test
    void rolling_update_without_waiting_returns_the_task_id_as_pending() throws Exception {
        stub.on("POST", "/pools/" + POOL + "/actions/rolling_update", Response.accepted("t-roll"));

        var output = rollingUpdate().waitForCompletion(prop(false)).build().run(runContext());

        assertThat(output.getStatus(), is("pending"));
        assertThat(stub.requests("GET", "/tasks/t-roll"), empty());
    }

    @Test
    void rolling_update_fails_with_the_xo_message_when_the_xo_task_fails() {
        stub.on("POST", "/pools/" + POOL + "/actions/rolling_update", Response.accepted("t-roll"))
            .on("GET", "/tasks/t-roll", Response.json(200, taskJson("t-roll", "failure", "{\"message\":\"host node-02 has VMs that cannot be migrated\"}")));

        var e = assertThrows(IllegalStateException.class, () -> rollingUpdate().build().run(runContext()));

        assertThat(e.getMessage(), containsString("'t-roll'"));
        assertThat(e.getMessage(), containsString("host node-02 has VMs that cannot be migrated"));
    }

    @Test
    void rolling_update_explains_a_403_and_a_404() {
        stub.on("POST", "/pools/" + POOL + "/actions/rolling_update", Response.json(403, "{\"error\":\"Feature unauthorized\"}"));
        var forbidden = assertThrows(IllegalStateException.class, () -> rollingUpdate().build().run(runContext()));
        assertThat(forbidden.getMessage(), containsString("rolling update of pool " + POOL));
        assertThat(forbidden.getMessage(), containsString("HTTP 403"));
        assertThat(forbidden.getMessage(), containsString("ACLs"));

        stub.on("POST", "/pools/" + POOL + "/actions/rolling_update", Response.json(404, "{\"error\":\"no such pool\"}"));
        var missing = assertThrows(IllegalStateException.class, () -> rollingUpdate().build().run(runContext()));
        assertThat(missing.getMessage(), containsString("HTTP 404"));
        assertThat(missing.getMessage(), containsString("6.11.0"));
    }

    @Test
    void rolling_update_waits_up_to_six_hours_unless_told_otherwise() {
        assertThat(rollingUpdate().build().defaultWaitTimeout(), is(Duration.ofHours(6)));
    }

    @Test
    void rolling_update_requires_a_pool_id() {
        var task = RollingUpdate.builder().id(id()).type(RollingUpdate.class.getName()).url(prop(stub.url())).token(prop(TOKEN)).build();

        var e = assertThrows(IllegalArgumentException.class, () -> task.run(runContext()));

        assertThat(e.getMessage(), containsString("'poolId' is required"));
        assertThat(stub.requests(), empty());
    }

    @Test
    void killing_a_rolling_update_asks_xo_to_abort_its_task() throws Exception {
        var aborted = new AtomicBoolean();
        var waiting = new CountDownLatch(1);
        stub.on("POST", "/pools/" + POOL + "/actions/rolling_update", Response.accepted("t-roll"))
            .on("GET", "/tasks/t-roll", request -> {
                waiting.countDown();
                return Response.json(200, taskJson("t-roll", aborted.get() ? "interrupted" : "pending", "{}"));
            })
            .on("POST", "/tasks/t-roll/actions/abort", request -> {
                aborted.set(true);
                return Response.accepted("abort-1");
            })
            .on("GET", "/tasks/abort-1", Response.json(200, taskJson("abort-1", "success", "null")));
        var task = rollingUpdate().build();
        var executor = Executors.newSingleThreadExecutor();
        try {
            var run = executor.submit(() -> task.run(runContext()));
            assertThat(waiting.await(10, TimeUnit.SECONDS), is(true));

            task.kill();

            var e = assertThrows(ExecutionException.class, () -> run.get(10, TimeUnit.SECONDS));
            assertThat(e.getCause(), instanceOf(IllegalStateException.class));
            assertThat(e.getCause().getMessage(), anyOf(containsString("interrupted"), containsString("Killed")));
            assertThat(stub.requests("POST", "/tasks/t-roll/actions/abort"), hasSize(1));
        } finally {
            executor.shutdownNow();
        }
    }
}
