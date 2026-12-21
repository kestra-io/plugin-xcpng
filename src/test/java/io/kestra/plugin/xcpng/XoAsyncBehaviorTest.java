package io.kestra.plugin.xcpng;

import io.kestra.plugin.xcpng.XoStubServer.Response;
import io.kestra.plugin.xcpng.vm.StartVm;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.anyOf;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThan;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;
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
                return Response.accepted("abort-1");
            })
            .on("GET", "/tasks/abort-1", Response.json(200, taskJson("abort-1", "success", "null")));

        var task = start().build();
        var executor = Executors.newSingleThreadExecutor();
        try {
            var run = executor.submit(() -> task.run(runContext()));
            assertThat(waiting.await(10, TimeUnit.SECONDS), is(true));

            task.kill();
            task.kill();

            var e = assertThrows(ExecutionException.class, () -> run.get(10, TimeUnit.SECONDS));
            assertThat(e.getCause(), instanceOf(IllegalStateException.class));
            assertThat(e.getCause().getMessage(), anyOf(containsString("interrupted"), containsString("Killed")));
            assertThat(stub.requests("POST", "/tasks/t1/actions/abort"), hasSize(1));
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void kill_returns_at_once_and_the_client_outlives_a_slow_abort() throws Exception {
        var waiting = new CountDownLatch(1);
        var abortReceived = new CountDownLatch(1);
        var releaseAbort = new CountDownLatch(1);
        stub.on("POST", "/vms/vm-1/actions/start", Response.accepted("t1"))
            .on("GET", "/tasks/t1", request -> {
                waiting.countDown();
                return Response.json(200, taskJson("t1", "pending", "{}"));
            })
            .on("POST", "/tasks/t1/actions/abort", request -> {
                abortReceived.countDown();
                try {
                    releaseAbort.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return Response.accepted("abort-1");
            })
            .on("GET", "/tasks/abort-1", Response.json(200, taskJson("abort-1", "success", "null")));

        var task = start().build();
        var executor = Executors.newSingleThreadExecutor();
        try {
            var runThread = new AtomicReference<Thread>();
            var run = executor.submit(() -> {
                runThread.set(Thread.currentThread());
                return task.run(runContext());
            });
            assertThat(waiting.await(10, TimeUnit.SECONDS), is(true));

            var startedAt = System.nanoTime();
            task.kill();
            task.kill();
            assertThat(Duration.ofNanos(System.nanoTime() - startedAt).toMillis(), lessThan(1000L));

            assertThat(abortReceived.await(10, TimeUnit.SECONDS), is(true));
            // the abort is still in flight: the run must be parked in the bounded join, not returned (and closed its client)
            assertThat(parkedInJoinAbort(runThread.get(), Duration.ofSeconds(10)), is(true));
            assertThat(run.isDone(), is(false));

            releaseAbort.countDown();
            var e = assertThrows(ExecutionException.class, () -> run.get(10, TimeUnit.SECONDS));
            assertThat(e.getCause().getMessage(), containsString("Killed"));
            assertThat(stub.requests("POST", "/tasks/t1/actions/abort"), hasSize(1));
            assertThat(stub.requests("GET", "/tasks/abort-1"), hasSize(1));
        } finally {
            releaseAbort.countDown();
            executor.shutdownNow();
        }
    }

    private static boolean parkedInJoinAbort(Thread thread, Duration timeout) throws InterruptedException {
        var deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (Arrays.stream(thread.getStackTrace()).anyMatch(frame -> "joinAbort".equals(frame.getMethodName()))) {
                return true;
            }
            Thread.sleep(20);
        }
        return false;
    }

    @Test
    void a_kill_before_the_task_id_is_known_aborts_the_xo_task() {
        stub.on("POST", "/vms/vm-1/actions/start", Response.accepted("t1"))
            .on("POST", "/tasks/t1/actions/abort", Response.accepted("abort-1"))
            .on("GET", "/tasks/abort-1", Response.json(200, taskJson("abort-1", "success", "null")));

        var task = start().build();
        task.kill();
        task.kill();

        var e = assertThrows(IllegalStateException.class, () -> task.run(runContext()));
        assertThat(e.getMessage(), containsString("Killed"));
        assertThat(e.getMessage(), containsString("t1"));
        assertThat(stub.requests("POST", "/tasks/t1/actions/abort"), hasSize(1));
        assertThat(stub.requests("GET", "/tasks/t1"), hasSize(0));
    }

    @Test
    void a_kill_before_the_task_id_is_known_aborts_even_without_waiting() {
        stub.on("POST", "/vms/vm-1/actions/start", Response.accepted("t1"))
            .on("POST", "/tasks/t1/actions/abort", Response.accepted("abort-1"))
            .on("GET", "/tasks/abort-1", Response.json(200, taskJson("abort-1", "success", "null")));

        var task = start().waitForCompletion(prop(false)).build();
        task.kill();

        assertThrows(IllegalStateException.class, () -> task.run(runContext()));
        assertThat(stub.requests("POST", "/tasks/t1/actions/abort"), hasSize(1));
    }

    private List<String> abortLogs(String abortTaskJson) {
        stub.on("POST", "/tasks/t1/actions/abort", Response.accepted("abort-1"))
            .on("GET", "/tasks/abort-1", Response.json(200, abortTaskJson));
        var logs = new CopyOnWriteArrayList<String>();
        try (var client = XoClientFactory.create(new XoConnection(stub.url() + "/rest/v0", TOKEN, null, null, false, Duration.ofSeconds(2), Duration.ofSeconds(5)))) {
            AbstractXoAsyncTask.abort(client, "t1", recordingLogger(logs));
        }
        return logs;
    }

    @Test
    void a_refused_abort_is_logged_as_a_warning_with_the_reason_and_never_as_aborted() {
        var logs = abortLogs(taskJson(
            "abort-1", "failure", "{\"code\":5,\"message\":\"forbidden operation: abort\",\"data\":{\"operation\":\"abort\",\"reason\":\"this task cannot be aborted\"}}"
        ));

        assertThat(logs, hasSize(1));
        assertThat(logs.getFirst(), startsWith("warn: "));
        assertThat(logs.getFirst(), containsString("refused to abort task t1 (this task cannot be aborted)"));
        assertThat(logs.getFirst(), containsString("keeps running"));
        assertThat(logs.getFirst(), not(containsString("Aborted")));
    }

    @Test
    void an_abort_task_that_succeeded_only_claims_that_xo_accepted_the_request() {
        var logs = abortLogs(taskJson("abort-1", "success", "null"));

        assertThat(logs, hasSize(1));
        assertThat(logs.getFirst(), startsWith("info: Xen Orchestra accepted the request to abort task t1"));
        assertThat(logs.getFirst(), not(containsString("Aborted")));
    }

    @Test
    void xapi_error_codes_get_an_explanation_and_keep_the_original_text() {
        stub.on("POST", "/vms/vm-1/actions/start", Response.accepted("t1"))
            .on("GET", "/tasks/t1", Response.json(200, taskJson("t1", "failure", "{\"message\":\"VM_BAD_POWER_STATE(OpaqueRef:abc, halted, running)\"}")));

        var e = assertThrows(IllegalStateException.class, () -> start().build().run(runContext()));

        assertThat(e.getMessage(), containsString("VM_BAD_POWER_STATE(OpaqueRef:abc, halted, running)"));
        assertThat(e.getMessage(), containsString("the VM is running but this operation needs it halted"));
    }

    @Test
    void a_missing_guest_tools_feature_gets_a_hint() {
        stub.on("POST", "/vms/vm-1/actions/start", Response.accepted("t1"))
            .on("GET", "/tasks/t1", Response.json(200, taskJson("t1", "failure", "{\"message\":\"VM_LACKS_FEATURE(OpaqueRef:abc)\"}")));

        var e = assertThrows(IllegalStateException.class, () -> start().build().run(runContext()));

        assertThat(e.getMessage(), containsString("VM_LACKS_FEATURE(OpaqueRef:abc)"));
        assertThat(e.getMessage(), containsString("guest tools"));
        assertThat(e.getMessage(), containsString("force: true"));
    }

    @Test
    void http_errors_keep_xo_json_bodies_on_one_line_and_get_the_hint_too() {
        stub.on("POST", "/vms/vm-1/actions/start", Response.json(500, "{\n  \"message\": \"VM_BAD_POWER_STATE(OpaqueRef:abc, halted, running)\",\n  \"data\": {\n    \"a\": 1\n  }\n}"));

        var e = assertThrows(IllegalStateException.class, () -> start().build().run(runContext()));

        assertThat(e.getMessage(), not(containsString("\n")));
        assertThat(e.getMessage(), containsString("\"a\":1"));
        assertThat(e.getMessage(), containsString("needs it halted"));
    }

    @Test
    void non_json_http_bodies_are_collapsed_to_one_line() {
        stub.on("POST", "/vms/vm-1/actions/start", Response.json(500, "line one\n   line two\n"));

        var e = assertThrows(IllegalStateException.class, () -> start().build().run(runContext()));

        assertThat(e.getMessage(), containsString("line one line two"));
        assertThat(e.getMessage(), not(containsString("\n")));
    }
}
