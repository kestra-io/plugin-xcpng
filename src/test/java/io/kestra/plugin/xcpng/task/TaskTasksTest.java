package io.kestra.plugin.xcpng.task;

import io.kestra.plugin.xcpng.AbstractXoStubTest;
import io.kestra.plugin.xcpng.XoStubServer.Response;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;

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

    private AbortTask.AbortTaskBuilder<?, ?> abort() {
        return AbortTask.builder().id(id()).type(AbortTask.class.getName()).url(prop(stub.url())).token(prop(TOKEN)).taskId(prop("t1"));
    }

    @Test
    void abort_task_succeeds_when_the_xo_task_ends_interrupted() throws Exception {
        stub.on("POST", "/tasks/t1/actions/abort", Response.accepted("t1"))
            .on("GET", "/tasks/t1", Response.json(200, taskJson("t1", "interrupted", "{}")));

        var output = abort().build().run(runContext());

        assertThat(stub.requests("POST", "/tasks/t1/actions/abort"), hasSize(1));
        assertThat(output.getTaskId(), is("t1"));
        assertThat(output.getStatus(), is("interrupted"));
    }

    @Test
    void abort_task_fails_when_xo_ignored_the_abort_and_the_task_succeeded() {
        stub.on("POST", "/tasks/t1/actions/abort", Response.accepted("t1"))
            .on("GET", "/tasks/t1", Response.json(200, taskJson("t1", "success", "\"vm-copy\"")));

        var e = assertThrows(IllegalStateException.class, () -> abort().build().run(runContext()));

        assertThat(e.getMessage(), containsString("'t1'"));
        assertThat(e.getMessage(), containsString("ended as 'success'"));
        assertThat(e.getMessage(), containsString("did not honor the abort"));
    }

    @Test
    void abort_task_fails_when_the_xo_task_ended_in_failure() {
        stub.on("POST", "/tasks/t1/actions/abort", Response.accepted("t1"))
            .on("GET", "/tasks/t1", Response.json(200, taskJson("t1", "failure", "{\"message\":\"boom\"}")));

        var e = assertThrows(IllegalStateException.class, () -> abort().build().run(runContext()));

        assertThat(e.getMessage(), containsString("ended as 'failure'"));
    }

    @Test
    void abort_task_fails_when_the_xo_task_is_still_running_at_the_timeout() {
        stub.on("POST", "/tasks/t1/actions/abort", Response.accepted("t1"))
            .on("GET", "/tasks/t1", Response.json(200, taskJson("t1", "pending", "{}")));

        var e = assertThrows(IllegalStateException.class, () -> abort().waitTimeout(prop(Duration.ofSeconds(1))).build().run(runContext()));

        assertThat(e.getMessage(), containsString("still running"));
        assertThat(e.getMessage(), containsString("'t1'"));
    }

    @Test
    void abort_task_reports_a_task_that_already_ended() {
        stub.on("POST", "/tasks/t1/actions/abort", Response.json(404, "{\"error\":\"no such task\"}"));

        var e = assertThrows(IllegalStateException.class, () -> abort().build().run(runContext()));

        assertThat(e.getMessage(), containsString("already ended"));
        assertThat(e.getMessage(), containsString("'t1'"));
    }
}
