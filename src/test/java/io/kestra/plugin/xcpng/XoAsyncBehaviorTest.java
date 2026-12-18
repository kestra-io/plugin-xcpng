package io.kestra.plugin.xcpng;

import io.kestra.plugin.xcpng.XoStubServer.Response;
import io.kestra.plugin.xcpng.vm.StartVm;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertThrows;

class XoAsyncBehaviorTest extends AbstractXoStubTest {
    private StartVm.StartVmBuilder<?, ?> start() {
        return StartVm.builder()
            .id(id())
            .type(StartVm.class.getName())
            .url(prop(stub.url()))
            .token(prop(TOKEN))
            .vmId(prop("vm-1"));
    }

    @Test
    void waits_for_the_xo_task_until_it_succeeds() throws Exception {
        var polls = new AtomicInteger();
        stub.on("POST", "/vms/vm-1/actions/start", Response.accepted("t1"))
            .on("GET", "/tasks/t1", request -> Response.json(200, taskJson("t1", polls.incrementAndGet() < 3 ? "pending" : "success", "{}")));

        var output = start().build().run(runContext());

        assertThat(output.getTaskId(), is("t1"));
        assertThat(output.getStatus(), is("success"));
        assertThat(polls.get(), is(3));
        assertThat(stub.requests("GET", "/tasks/t1").getFirst().query(), containsString("wait=true"));
    }

    @Test
    void sends_the_token_as_the_authentication_cookie() throws Exception {
        stub.on("POST", "/vms/vm-1/actions/start", Response.accepted("t1"))
            .on("GET", "/tasks/t1", Response.json(200, taskJson("t1", "success", "{}")));

        start().build().run(runContext());

        assertThat(stub.requests("POST", "/vms/vm-1/actions/start").getFirst().header("Cookie"), containsString("authenticationToken=" + TOKEN));
    }

    @Test
    void sends_basic_credentials_when_no_token_is_set() throws Exception {
        stub.on("POST", "/vms/vm-1/actions/start", Response.accepted("t1"))
            .on("GET", "/tasks/t1", Response.json(200, taskJson("t1", "success", "{}")));

        start().token(null).username(prop("admin")).password(prop("secret")).build().run(runContext());

        assertThat(stub.requests("POST", "/vms/vm-1/actions/start").getFirst().header("Authorization"), is("Basic YWRtaW46c2VjcmV0"));
        assertThat(stub.requests("POST", "/vms/vm-1/actions/start").getFirst().header("Cookie"), nullValue());
    }

    @Test
    void rejects_two_auth_forms_before_any_call() {
        var e = assertThrows(IllegalArgumentException.class, () -> start().username(prop("admin")).password(prop("secret")).build().run(runContext()));

        assertThat(e.getMessage(), containsString("not both"));
        assertThat(stub.requests(), hasSize(0));
    }

    @Test
    void fails_with_the_xo_error_message_when_the_task_fails() {
        stub.on("POST", "/vms/vm-1/actions/start", Response.accepted("t1"))
            .on("GET", "/tasks/t1", Response.json(200, taskJson("t1", "failure", "{\"message\":\"VM_BAD_POWER_STATE\"}")));

        var e = assertThrows(IllegalStateException.class, () -> start().build().run(runContext()));

        assertThat(e.getMessage(), containsString("'t1'"));
        assertThat(e.getMessage(), containsString("failure"));
        assertThat(e.getMessage(), containsString("VM_BAD_POWER_STATE"));
    }

    @Test
    void fails_on_timeout_and_leaves_the_xo_task_running() {
        stub.on("POST", "/vms/vm-1/actions/start", Response.accepted("t1"))
            .on("GET", "/tasks/t1", Response.json(200, taskJson("t1", "pending", "{}")));

        var e = assertThrows(IllegalStateException.class, () -> start().waitTimeout(prop(Duration.ofSeconds(1))).build().run(runContext()));

        assertThat(e.getMessage(), containsString("Timed out"));
        assertThat(e.getMessage(), containsString("WaitForTask"));
        assertThat(stub.requests("POST", "/tasks/t1/actions/abort"), hasSize(0));
    }

    @Test
    void returns_immediately_when_not_waiting() throws Exception {
        stub.on("POST", "/vms/vm-1/actions/start", Response.accepted("t1"));

        var output = start().waitForCompletion(prop(false)).build().run(runContext());

        assertThat(output.getTaskId(), is("t1"));
        assertThat(output.getStatus(), is("pending"));
        assertThat(stub.requests("GET", "/tasks/t1"), hasSize(0));
    }

    @Test
    void maps_a_403_to_an_rbac_hint() {
        stub.on("POST", "/vms/vm-1/actions/start", Response.json(403, "{\"error\":\"unauthorized\"}"));

        var e = assertThrows(IllegalStateException.class, () -> start().build().run(runContext()));

        assertThat(e.getMessage(), containsString("HTTP 403"));
        assertThat(e.getMessage(), containsString("unauthorized"));
        assertThat(e.getMessage(), containsString("ACL"));
    }

    @Test
    void kill_aborts_the_xo_task() throws Exception {
        var aborted = new AtomicBoolean();
        var waiting = new java.util.concurrent.CountDownLatch(1);
        stub.on("POST", "/vms/vm-1/actions/start", Response.accepted("t1"))
            .on("GET", "/tasks/t1", request -> {
                waiting.countDown();
                return Response.json(200, taskJson("t1", aborted.get() ? "interrupted" : "pending", "{}"));
            })
            .on("POST", "/tasks/t1/actions/abort", request -> {
                aborted.set(true);
                return Response.accepted("t1");
            });

        var task = start().build();
        var executor = Executors.newSingleThreadExecutor();
        try {
            var run = executor.submit(() -> task.run(runContext()));
            assertThat(waiting.await(10, TimeUnit.SECONDS), is(true));

            task.kill();
            task.kill();

            var e = assertThrows(ExecutionException.class, () -> run.get(10, TimeUnit.SECONDS));
            assertThat(e.getCause(), instanceOf(IllegalStateException.class));
            assertThat(e.getCause().getMessage(), containsString("interrupted"));
            assertThat(stub.requests("POST", "/tasks/t1/actions/abort"), hasSize(1));
        } finally {
            executor.shutdownNow();
        }
    }
}
