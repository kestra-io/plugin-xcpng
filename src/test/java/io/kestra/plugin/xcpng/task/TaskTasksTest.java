package io.kestra.plugin.xcpng.task;

import io.kestra.plugin.xcpng.AbstractXoStubTest;
import io.kestra.plugin.xcpng.XoStubServer.Request;
import io.kestra.plugin.xcpng.XoStubServer.Response;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;
import java.util.function.Function;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertThrows;

class TaskTasksTest extends AbstractXoStubTest {
    @Test
    void wait_for_task_returns_the_result() throws Exception {
        stub.on("GET", "/tasks/t1", Response.json(200, taskJson("t1", "success", "{\"id\":\"vm-1\"}")));

        var output = WaitForTask.builder().id(id()).type(WaitForTask.class.getName()).url(prop(stub.url())).token(prop(TOKEN)).taskId(prop("t1")).build().run(runContext());

        assertThat(output.getStatus(), is("success"));
        assertThat(((Map<?, ?>) output.getResult()).get("id"), is("vm-1"));
    }

    @Test
    void wait_for_task_accepts_a_plain_string_result() throws Exception {
        stub.on("GET", "/tasks/t1", Response.json(200, taskJson("t1", "success", "\"vm-plain\"")));

        var output = WaitForTask.builder().id(id()).type(WaitForTask.class.getName()).url(prop(stub.url())).token(prop(TOKEN)).taskId(prop("t1")).build().run(runContext());

        assertThat(output.getResult(), is("vm-plain"));
    }

    @Test
    void wait_for_task_reports_a_non_json_body_as_an_unexpected_response() {
        stub.on("GET", "/tasks/t1", Response.json(200, "<html>login</html>"));

        var e = assertThrows(IllegalStateException.class, () -> WaitForTask.builder().id(id()).type(WaitForTask.class.getName())
            .url(prop(stub.url())).token(prop(TOKEN)).taskId(prop("t1")).build().run(runContext()));

        assertThat(e.getMessage(), containsString("Unexpected response"));
        assertThat(e.getMessage(), not(containsString("cannot reach")));
    }

    @Test
    void wait_for_task_fails_when_the_task_failed() {
        stub.on("GET", "/tasks/t1", Response.json(200, taskJson("t1", "failure", "{\"message\":\"boom\"}")));

        var e = assertThrows(IllegalStateException.class, () -> WaitForTask.builder().id(id()).type(WaitForTask.class.getName())
            .url(prop(stub.url())).token(prop(TOKEN)).taskId(prop("t1")).build().run(runContext()));

        assertThat(e.getMessage(), containsString("boom"));
    }

    @Test
    void wait_for_task_times_out() {
        stub.on("GET", "/tasks/t1", Response.json(200, taskJson("t1", "pending", "{}")));

        var e = assertThrows(IllegalStateException.class, () -> WaitForTask.builder().id(id()).type(WaitForTask.class.getName())
            .url(prop(stub.url())).token(prop(TOKEN)).taskId(prop("t1")).waitTimeout(prop(Duration.ofSeconds(1))).build().run(runContext()));

        assertThat(e.getMessage(), containsString("Timed out"));
    }

    @Test
    void wait_for_task_gives_up_early_on_an_xo_that_never_answered() {
        var task = WaitForTask.builder().id(id()).type(WaitForTask.class.getName())
            .url(prop("http://127.0.0.1:1")).token(prop(TOKEN)).taskId(prop("t1")).build();
        task.firstAnswerTolerance(Duration.ofMillis(200));

        var e = assertThrows(IllegalStateException.class, () -> task.run(runContext()));

        assertThat(e.getMessage(), containsString("Gave up after PT0.2S"));
    }

    private AbortTask.AbortTaskBuilder<?, ?> abort() {
        return AbortTask.builder().id(id()).type(AbortTask.class.getName()).url(prop(stub.url())).token(prop(TOKEN)).taskId(prop("t1"));
    }

    @Test
    void abort_task_succeeds_when_the_xo_task_ends_interrupted() throws Exception {
        stub.on("POST", "/tasks/t1/actions/abort", Response.accepted("t1"))
            .on("GET", "/tasks/t1", runningThenEnds("interrupted", "{}"));

        abort().build().run(runContext());

        assertThat(stub.requests("POST", "/tasks/t1/actions/abort"), hasSize(1));
    }

    @Test
    void abort_task_fails_when_xo_ignored_the_abort_and_the_task_succeeded() {
        stub.on("POST", "/tasks/t1/actions/abort", Response.accepted("t1"))
            .on("GET", "/tasks/t1", runningThenEnds("success", "\"vm-copy\""));

        var e = assertThrows(IllegalStateException.class, () -> abort().build().run(runContext()));

        assertThat(e.getMessage(), containsString("'t1'"));
        assertThat(e.getMessage(), containsString("ended as 'success'"));
        assertThat(e.getMessage(), containsString("did not honor the abort"));
    }

    @Test
    void abort_task_fails_when_the_xo_task_ended_in_failure() {
        stub.on("POST", "/tasks/t1/actions/abort", Response.accepted("t1"))
            .on("GET", "/tasks/t1", runningThenEnds("failure", "{\"message\":\"boom\"}"));

        var e = assertThrows(IllegalStateException.class, () -> abort().build().run(runContext()));

        assertThat(e.getMessage(), containsString("ended as 'failure'"));
    }

    @Test
    void abort_task_fails_when_the_xo_task_is_still_running_at_the_timeout() {
        stub.on("POST", "/tasks/t1/actions/abort", Response.accepted("t1"))
            .on("GET", "/tasks/t1", runningThenEnds("pending", "{}"));

        var e = assertThrows(IllegalStateException.class, () -> abort().waitTimeout(prop(Duration.ofSeconds(1))).build().run(runContext()));

        assertThat(e.getMessage(), containsString("still running"));
        assertThat(e.getMessage(), containsString("'t1'"));
    }

    @Test
    void abort_task_says_when_the_outcome_could_not_be_read() {
        var reads = new java.util.concurrent.atomic.AtomicInteger();
        stub.on("POST", "/tasks/t1/actions/abort", Response.accepted("t1"))
            .on("GET", "/tasks/t1", request -> reads.incrementAndGet() == 1
                ? Response.json(200, taskJson("t1", "pending", "null"))
                : Response.json(503, "{}"));

        var e = assertThrows(IllegalStateException.class, () -> abort().waitTimeout(prop(java.time.Duration.ofSeconds(1))).build().run(runContext()));

        assertThat(e.getMessage(), containsString("its outcome could not be read"));
        assertThat(e.getMessage(), containsString("HTTP 503"));
    }

    @Test
    void abort_task_does_not_abort_a_task_that_already_ended() {
        stub.on("GET", "/tasks/t1", Response.json(200, taskJson("t1", "success", "{}")));

        var e = assertThrows(IllegalStateException.class, () -> abort().build().run(runContext()));

        assertThat(e.getMessage(), containsString("'t1' already ended as 'success'"));
        assertThat(stub.requests("POST", "/tasks/t1/actions/abort"), hasSize(0));
    }

    @Test
    void abort_task_reports_an_unknown_task() {
        stub.on("GET", "/tasks/t1", Response.json(404, "{\"error\":\"no such task\"}"));

        var e = assertThrows(IllegalStateException.class, () -> abort().build().run(runContext()));

        assertThat(e.getMessage(), containsString("'t1' cannot be aborted (HTTP 404)"));
        assertThat(stub.requests("POST", "/tasks/t1/actions/abort"), hasSize(0));
    }

    // the plain read before the abort sees a running task, the long-poll after it sees the final status
    private static Function<Request, Response> runningThenEnds(String status, String resultJson) {
        return request -> request.query() != null && request.query().contains("wait=true")
            ? Response.json(200, taskJson("t1", status, resultJson))
            : Response.json(200, taskJson("t1", "pending", "{}"));
    }
}
