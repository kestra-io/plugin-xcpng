package io.kestra.plugin.xcpng.backup;

import io.kestra.core.models.tasks.common.FetchType;
import io.kestra.core.runners.RunContext;
import io.kestra.plugin.xcpng.AbstractXoStubTest;
import io.kestra.plugin.xcpng.XoStubServer;
import io.kestra.plugin.xcpng.XoStubServer.Response;
import org.junit.jupiter.api.Test;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.anyOf;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.lessThan;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertThrows;

class BackupTasksTest extends AbstractXoStubTest {
    private static final String RUN = "/schedules/sched-1/actions/run";

    private String queryOf(String method, String path) {
        return URLDecoder.decode(stub.requests(method, path).getFirst().query(), StandardCharsets.UTF_8);
    }

    private ListBackupJobs.ListBackupJobsBuilder<?, ?> jobs() {
        return ListBackupJobs.builder().id(id()).type(ListBackupJobs.class.getName()).url(prop(stub.url())).token(prop(TOKEN));
    }

    private RunBackupJob.RunBackupJobBuilder<?, ?> run() {
        return RunBackupJob.builder().id(id()).type(RunBackupJob.class.getName()).url(prop(stub.url())).token(prop(TOKEN)).scheduleId(prop("sched-1"));
    }

    @Test
    void list_backup_jobs_by_type_reads_the_current_route_with_an_anchored_type_filter() throws Exception {
        stub.on("GET", "/backup-jobs", Response.json(200, "[{\"id\":\"job-1\",\"name\":\"nightly\",\"type\":\"backup\",\"mode\":\"delta\"}]"));

        var output = jobs().jobType(prop(ListBackupJobs.JobType.VM)).build().run(runContext());

        assertThat(output.getItems().getFirst().get("mode"), is("delta"));
        var query = queryOf("GET", "/backup-jobs");
        assertThat(query, containsString("fields=id,name,type,mode"));
        assertThat(query, containsString("filter=type:/^backup$/"));
        assertThat(stub.requests("GET", "/backup/jobs/vm"), hasSize(0));
    }

    @Test
    void the_type_filter_sent_for_each_job_type_and_combined_with_the_user_filter() throws Exception {
        stub.on("GET", "/backup-jobs", Response.json(200, "[]"));

        jobs().jobType(prop(ListBackupJobs.JobType.MIRROR)).build().run(runContext());
        jobs().jobType(prop(ListBackupJobs.JobType.METADATA)).filter(prop("name:nightly")).build().run(runContext());
        jobs().jobType(prop(ListBackupJobs.JobType.ALL)).filter(prop("name:nightly")).build().run(runContext());
        jobs().build().run(runContext());

        var queries = stub.requests("GET", "/backup-jobs").stream().map(r -> URLDecoder.decode(r.query(), StandardCharsets.UTF_8)).toList();
        assertThat(queries.get(0), containsString("filter=type:/^mirrorBackup$/"));
        assertThat(queries.get(0), not(containsString("(")));
        assertThat(queries.get(1), containsString("filter=type:/^metadataBackup$/ (name:nightly)"));
        assertThat(queries.get(2), containsString("filter=name:nightly&"));
        assertThat(queries.get(3), not(containsString("filter")));
    }

    @Test
    void list_all_backup_jobs_keeps_every_job_kind_as_raw_json() throws Exception {
        stub.on("GET", "/backup-jobs", Response.json(
            200, "[{\"id\":\"job-1\",\"name\":\"nightly\",\"type\":\"backup\",\"mode\":\"delta\"},{\"id\":\"job-2\",\"name\":\"meta\",\"type\":\"metadataBackup\"}]"
        ));

        var output = jobs().limit(prop(10)).build().run(runContext());

        assertThat(output.getSize(), is(2));
        assertThat(output.getItems().get(1).get("type"), is("metadataBackup"));
        assertThat(queryOf("GET", "/backup-jobs"), containsString("limit=10"));
    }

    @Test
    void list_backup_jobs_without_fields_returns_ids_and_hrefs() throws Exception {
        stub.on("GET", "/backup-jobs", Response.json(200, "[\"/rest/v0/backup-jobs/job-1\"]"));

        var output = jobs().fields(prop(List.of("id"))).fetchType(prop(FetchType.FETCH_ONE)).build().run(runContext());

        assertThat(output.getItem().get("id"), is("job-1"));
    }

    @Test
    void list_backup_jobs_surfaces_a_403() {
        stub.on("GET", "/backup-jobs", Response.json(403, "{\"error\":\"forbidden\"}"));

        var e = assertThrows(IllegalStateException.class, () -> jobs().build().run(runContext()));

        assertThat(e.getMessage(), containsString("HTTP 403"));
    }

    @Test
    void list_backup_archives_filters_on_the_repositories() throws Exception {
        stub.on("GET", "/backup-archives", Response.json(
            200, "[{\"id\":\"repo-1//vm-1/2024\",\"backupRepository\":\"repo-1\",\"mode\":\"delta\",\"size\":1024,\"timestamp\":1700000000000,\"vm\":{\"uuid\":\"vm-1\"}}]"
        ));

        var output = ListBackupArchives.builder().id(id()).type(ListBackupArchives.class.getName()).url(prop(stub.url())).token(prop(TOKEN))
            .backupRepository(prop(List.of("repo-1", "repo-2"))).build().run(runContext());

        assertThat(output.getSize(), is(1));
        assertThat(output.getItems().getFirst().get("backupRepository"), is("repo-1"));
        assertThat(output.getItems().getFirst().get("size"), is(1024L));
        var query = queryOf("GET", "/backup-archives");
        assertThat(query, containsString("backup-repository=repo-1"));
        assertThat(query, containsString("backup-repository=repo-2"));
    }

    private GetBackupLogs.GetBackupLogsBuilder<?, ?> logs() {
        return GetBackupLogs.builder().id(id()).type(GetBackupLogs.class.getName()).url(prop(stub.url())).token(prop(TOKEN));
    }

    @Test
    void list_backup_logs_keeps_the_nested_tasks() throws Exception {
        stub.on("GET", "/backup-logs", Response.json(
            200,
            "[{\"id\":\"1700000000000\",\"jobId\":\"job-1\",\"status\":\"failure\",\"start\":1700000000000,\"end\":1700000060000,"
                + "\"tasks\":[{\"id\":\"1700000000001\",\"message\":\"backup VM\",\"status\":\"failure\",\"result\":{\"message\":\"disk full\"}}]}]"
        ));

        var output = logs().filter(prop("status:failure")).fields(prop(List.of("id", "jobId", "status", "tasks"))).build().run(runContext());

        assertThat(output.getSize(), is(1));
        var log = output.getItems().getFirst();
        assertThat(log.get("status"), is("failure"));
        assertThat(log.get("end"), is(1700000060000L));
        assertThat(((List<?>) log.get("tasks")), hasSize(1));
        assertThat(queryOf("GET", "/backup-logs"), containsString("filter=status:failure"));
    }

    @Test
    void list_backup_logs_defaults_to_the_summary_fields() throws Exception {
        stub.on("GET", "/backup-logs", Response.json(200, "[]"));

        logs().build().run(runContext());

        assertThat(queryOf("GET", "/backup-logs"), containsString("fields=id,jobId,message,status,start,end"));
    }

    @Test
    void get_one_backup_log_by_id() throws Exception {
        stub.on("GET", "/backup-logs/1700000000000", Response.json(
            200, "{\"id\":\"1700000000000\",\"jobId\":\"job-1\",\"status\":\"success\",\"tasks\":[{\"id\":\"t\",\"status\":\"success\",\"tasks\":[{\"id\":\"u\"}]}]}"
        ));

        var output = logs().logId(prop("1700000000000")).build().run(runContext());

        assertThat(output.getSize(), is(1));
        assertThat(output.getItem().get("jobId"), is("job-1"));
        assertThat(((List<?>) output.getItem().get("tasks")), hasSize(1));
        assertThat(output.getItems(), nullValue());
    }

    @Test
    void get_a_missing_backup_log_fails_with_the_http_status() {
        stub.on("GET", "/backup-logs/nope", Response.json(404, "{\"error\":\"no such object\"}"));

        var e = assertThrows(IllegalStateException.class, () -> logs().logId(prop("nope")).build().run(runContext()));

        assertThat(e.getMessage(), containsString("HTTP 404"));
        assertThat(e.getMessage(), containsString("get backup log nope"));
    }

    @Test
    void a_non_list_collection_response_fails_with_an_explicit_message() {
        stub.on("GET", "/backup-logs", Response.json(200, "{\"id\":\"1\"}"));

        var e = assertThrows(IllegalStateException.class, () -> logs().build().run(runContext()));

        assertThat(e.getMessage(), containsString("expected a JSON list"));
    }

    @Test
    void an_empty_response_body_fails_with_an_explicit_message() {
        stub.on("GET", "/backup-logs/empty", Response.json(200, ""));

        var e = assertThrows(IllegalStateException.class, () -> logs().logId(prop("empty")).build().run(runContext()));

        assertThat(e.getMessage(), containsString("empty response"));
    }

    private static final String BACKUP_TASK_PROPERTIES = "\"properties\":{\"name\":\"backup run\",\"scheduleId\":\"sched-1\",\"jobId\":\"job-1\"}";

    private static String backupTaskListItem(String id, long start) {
        return "{\"id\":\"" + id + "\",\"status\":\"pending\",\"start\":" + start + "," + BACKUP_TASK_PROPERTIES + "}";
    }

    private static String backupTask(String id, String status, String nested) {
        return "{\"id\":\"" + id + "\",\"status\":\"" + status + "\",\"start\":2000," + BACKUP_TASK_PROPERTIES + (nested == null ? "" : ",\"tasks\":" + nested) + "}";
    }

    /** The schedule run task XO answers: it ends `success` at once, as on a real XO, whatever the backup does. */
    private void scheduleRunTask() {
        stub.on("POST", RUN, Response.accepted("t-run"))
            .on("GET", "/tasks/t-run", Response.json(200, "{\"id\":\"t-run\",\"status\":\"success\",\"start\":1000,\"result\":null}"));
    }

    private RunBackupJob.RunBackupJobBuilder<?, ?> runFast() {
        return run().backupLookupTimeout(prop(Duration.ofSeconds(1)));
    }

    @Test
    void run_backup_job_waits_for_the_backup_run_task_not_the_schedule_task() throws Exception {
        scheduleRunTask();
        stub.on("GET", "/tasks", Response.json(200, "[" + backupTaskListItem("bk-1", 2000) + "]"))
            .on("GET", "/tasks/bk-1", Response.json(200, backupTask("bk-1", "success", null)));

        var output = runFast().build().run(runContext());

        assertThat(output.getTaskId(), is("t-run"));
        assertThat(output.getBackupTaskId(), is("bk-1"));
        assertThat(output.getBackupLogId(), nullValue());
        assertThat(output.getStatus(), is("success"));
        assertThat(queryOf("GET", "/tasks"), containsString("filter=properties:(scheduleId:sched-1) start:>=1000"));
        assertThat(stub.requests("GET", "/tasks/bk-1").getFirst().query(), containsString("wait=true"));
    }

    @Test
    void run_backup_job_picks_the_earliest_matching_backup_task_after_the_run() throws Exception {
        scheduleRunTask();
        stub.on("GET", "/tasks", Response.json(200, "[" + String.join(",",
            backupTaskListItem("old", 500),
            backupTaskListItem("later", 3000),
            backupTaskListItem("mine", 2000),
            "{\"id\":\"other-schedule\",\"status\":\"pending\",\"start\":1500,\"properties\":{\"name\":\"backup run\",\"scheduleId\":\"sched-2\"}}",
            "{\"id\":\"other-name\",\"status\":\"pending\",\"start\":1500,\"properties\":{\"name\":\"API call\",\"scheduleId\":\"sched-1\"}}"
        ) + "]"))
            .on("GET", "/tasks/mine", Response.json(200, backupTask("mine", "success", null)));

        assertThat(runFast().build().run(runContext()).getBackupTaskId(), is("mine"));
    }

    @Test
    void run_backup_job_fails_with_the_nested_message_when_the_backup_task_fails() {
        scheduleRunTask();
        stub.on("GET", "/tasks", Response.json(200, "[" + backupTaskListItem("bk-1", 2000) + "]"))
            .on("GET", "/tasks/bk-1", Response.json(200, backupTask(
                "bk-1", "failure", "[{\"status\":\"failure\",\"tasks\":[{\"status\":\"failure\",\"result\":{\"message\":\"no XAPI associated to 0000\",\"name\":\"Error\"}}]}]"
            )));

        var e = assertThrows(IllegalStateException.class, () -> runFast().build().run(runContext()));

        assertThat(e.getMessage(), containsString("The backup of schedule sched-1 failed"));
        assertThat(e.getMessage(), containsString("backup run task 'bk-1' ended with status 'failure'"));
        assertThat(e.getMessage(), containsString("no XAPI associated to 0000"));
    }

    @Test
    void run_backup_job_says_so_when_the_failed_backup_has_no_message() {
        scheduleRunTask();
        stub.on("GET", "/tasks", Response.json(200, "[" + backupTaskListItem("bk-1", 2000) + "]"))
            .on("GET", "/tasks/bk-1", Response.json(200, backupTask("bk-1", "failure", null)));

        var e = assertThrows(IllegalStateException.class, () -> runFast().build().run(runContext()));

        assertThat(e.getMessage(), containsString("no error message reported by XO"));
    }

    @Test
    void run_backup_job_bounds_the_task_list_by_start_when_xo_rejects_the_schedule_filter() throws Exception {
        scheduleRunTask();
        stub.on("GET", "/tasks", request -> URLDecoder.decode(request.query(), StandardCharsets.UTF_8).contains("properties:(scheduleId")
                ? Response.json(400, "{\"error\":\"parse error\"}")
                : Response.json(200, "[" + backupTaskListItem("bk-1", 2000) + "]"))
            .on("GET", "/tasks/bk-1", Response.json(200, backupTask("bk-1", "success", null)));

        assertThat(runFast().build().run(runContext()).getBackupTaskId(), is("bk-1"));
        var queries = stub.requests("GET", "/tasks").stream().map(r -> URLDecoder.decode(r.query(), StandardCharsets.UTF_8)).toList();
        assertThat(queries, hasSize(2));
        assertThat(queries.get(1), containsString("filter=start:>=1000"));
        assertThat(queries.get(1), not(containsString("properties:(")));
    }

    private static String backupLog(String status, String tasks) {
        return "{\"id\":\"3000\",\"jobId\":\"job-1\",\"scheduleId\":\"sched-1\",\"status\":\"" + status + "\",\"start\":3000" + (tasks == null ? "" : ",\"tasks\":" + tasks) + "}";
    }

    @Test
    void run_backup_job_falls_back_to_the_backup_log_when_there_is_no_backup_task() throws Exception {
        scheduleRunTask();
        stub.on("GET", "/tasks", Response.json(200, "[]"))
            .on("GET", "/backup-logs", Response.json(200, "[" + backupLog("success", null) + ",{\"id\":\"1\",\"scheduleId\":\"sched-1\",\"status\":\"failure\",\"start\":10}]"))
            .on("GET", "/backup-logs/3000", Response.json(200, backupLog("success", null)));

        var output = runFast().build().run(runContext());

        assertThat(output.getBackupLogId(), is("3000"));
        assertThat(output.getBackupTaskId(), nullValue());
        assertThat(output.getStatus(), is("success"));
        var query = queryOf("GET", "/backup-logs");
        assertThat(query, containsString("filter=scheduleId:sched-1 start:>=1000"));
        assertThat(query, containsString("fields=id,jobId,scheduleId,status,start,end&"));
        assertThat(query, not(containsString("tasks")));
    }

    @Test
    void run_backup_job_fails_from_the_backup_log_with_the_task_message() {
        scheduleRunTask();
        stub.on("GET", "/tasks", Response.json(200, "[]"))
            .on("GET", "/backup-logs", Response.json(200, "[" + backupLog("failure", null) + "]"))
            .on("GET", "/backup-logs/3000", Response.json(200, backupLog("failure", "[{\"status\":\"failure\",\"result\":{\"message\":\"remote unreachable\"}}]")));

        var e = assertThrows(IllegalStateException.class, () -> runFast().build().run(runContext()));

        assertThat(e.getMessage(), containsString("backup log '3000' ended with status 'failure'"));
        assertThat(e.getMessage(), containsString("remote unreachable"));
    }

    @Test
    void run_backup_job_waits_for_a_pending_backup_log() throws Exception {
        scheduleRunTask();
        var polls = new java.util.concurrent.atomic.AtomicInteger();
        stub.on("GET", "/tasks", Response.json(200, "[]"))
            .on("GET", "/backup-logs", Response.json(200, "[" + backupLog("pending", null) + "]"))
            .on("GET", "/backup-logs/3000", request -> Response.json(200, backupLog(polls.incrementAndGet() < 2 ? "pending" : "success", null)));

        var output = runFast().build().run(runContext());

        assertThat(output.getStatus(), is("success"));
        assertThat(polls.get(), is(2));
    }

    @Test
    void run_backup_job_fails_clearly_when_neither_a_backup_task_nor_a_log_appears() {
        scheduleRunTask();
        stub.on("GET", "/tasks", Response.json(200, "[]")).on("GET", "/backup-logs", Response.json(200, "[]"));

        var e = assertThrows(IllegalStateException.class, () -> runFast().build().run(runContext()));

        assertThat(e.getMessage(), containsString("no backup run task or backup log"));
        assertThat(e.getMessage(), containsString("scheduleId:sched-1"));
    }

    @Test
    void run_backup_job_ignores_a_backup_log_older_than_the_run() {
        scheduleRunTask();
        stub.on("GET", "/tasks", Response.json(200, "[]"))
            .on("GET", "/backup-logs", Response.json(200, "[{\"id\":\"1\",\"scheduleId\":\"sched-1\",\"status\":\"success\",\"start\":10}]"));

        var e = assertThrows(IllegalStateException.class, () -> runFast().build().run(runContext()));

        assertThat(e.getMessage(), containsString("no backup run task or backup log"));
    }

    @Test
    void run_backup_job_falls_back_to_the_location_header() throws Exception {
        stub.on("POST", RUN, new Response(202, "", Map.of("Location", "/rest/v0/tasks/t-run")))
            .on("GET", "/tasks/t-run", Response.json(200, "{\"id\":\"t-run\",\"status\":\"success\",\"start\":1000}"))
            .on("GET", "/tasks", Response.json(200, "[" + backupTaskListItem("bk-1", 2000) + "]"))
            .on("GET", "/tasks/bk-1", Response.json(200, backupTask("bk-1", "success", null)));

        assertThat(runFast().build().run(runContext()).getTaskId(), is("t-run"));
    }

    @Test
    void run_backup_job_fails_with_the_xo_error_message_when_the_schedule_task_fails() {
        stub.on("POST", RUN, Response.accepted("t-run"))
            .on("GET", "/tasks/t-run", Response.json(200, taskJson("t-run", "failure", "{\"message\":\"cannot start\"}")));

        var e = assertThrows(IllegalStateException.class, () -> run().build().run(runContext()));

        assertThat(e.getMessage(), containsString("'t-run'"));
        assertThat(e.getMessage(), containsString("cannot start"));
        assertThat(stub.requests("GET", "/tasks"), hasSize(0));
    }

    @Test
    void run_backup_job_times_out_on_the_backup_task_and_leaves_it_running() {
        scheduleRunTask();
        stub.on("GET", "/tasks", Response.json(200, "[" + backupTaskListItem("bk-1", 2000) + "]"))
            .on("GET", "/tasks/bk-1", Response.json(200, backupTask("bk-1", "pending", null)));

        var e = assertThrows(IllegalStateException.class, () -> runFast().waitTimeout(prop(Duration.ofSeconds(2))).build().run(runContext()));

        assertThat(e.getMessage(), containsString("Timed out"));
        assertThat(stub.requests("POST", "/tasks/bk-1/actions/abort"), hasSize(0));
    }

    @Test
    void run_backup_job_returns_only_the_schedule_task_and_its_xo_start_when_not_waiting() throws Exception {
        stub.on("POST", RUN, Response.accepted("t-run"))
            .on("GET", "/tasks/t-run", Response.json(200, "{\"start\":1797855973888}"));

        var output = run().waitForCompletion(prop(false)).build().run(runContext());

        assertThat(output.getTaskId(), is("t-run"));
        assertThat(output.getStatus(), is("pending"));
        assertThat(output.getRunStart(), is(1797855973888L));
        assertThat(output.getBackupTaskId(), nullValue());
        assertThat(stub.requests("GET", "/tasks"), hasSize(0));
        assertThat(queryOf("GET", "/tasks/t-run"), containsString("fields=start"));
    }

    @Test
    void run_backup_job_sets_the_xo_start_when_waiting_too() throws Exception {
        scheduleRunTask();
        stub.on("GET", "/tasks", Response.json(200, "[" + backupTaskListItem("bk-1", 2000) + "]"))
            .on("GET", "/tasks/bk-1", Response.json(200, backupTask("bk-1", "success", null)));

        assertThat(runFast().build().run(runContext()).getRunStart(), is(1000L));
    }

    @Test
    void run_backup_job_leaves_the_run_start_empty_instead_of_failing_when_the_task_cannot_be_read() throws Exception {
        stub.on("POST", RUN, Response.accepted("t-run"))
            .on("GET", "/tasks/t-run", Response.json(500, "{\"error\":\"boom\"}"));

        var output = run().waitForCompletion(prop(false)).build().run(runContext());

        assertThat(output.getRunStart(), nullValue());
        assertThat(output.getTaskId(), is("t-run"));
        assertThat(output.getStatus(), is("pending"));
        assertThat(stub.requests("GET", "/tasks/t-run"), hasSize(1));
    }

    @Test
    void run_backup_job_waits_two_hours_by_default() {
        assertThat(run().build().defaultWaitTimeout(), is(Duration.ofHours(2)));
        assertThat(run().build().getWaitTimeout(), nullValue());
    }

    @Test
    void run_backup_job_maps_a_404_to_an_actionable_error() {
        stub.on("POST", RUN, Response.json(404, "{\"error\":\"no such schedule\"}"));

        var e = assertThrows(IllegalStateException.class, () -> run().build().run(runContext()));

        assertThat(e.getMessage(), containsString("HTTP 404"));
        assertThat(e.getMessage(), containsString("run schedule sched-1"));
    }

    @Test
    void kill_aborts_the_running_backup_task() throws Exception {
        scheduleRunTask();
        var aborted = new AtomicBoolean();
        var waiting = new CountDownLatch(1);
        stub.on("GET", "/tasks", Response.json(200, "[" + backupTaskListItem("bk-1", 2000) + "]"))
            .on("GET", "/tasks/bk-1", request -> {
                waiting.countDown();
                return Response.json(200, backupTask("bk-1", aborted.get() ? "interrupted" : "pending", null));
            })
            .on("POST", "/tasks/bk-1/actions/abort", request -> {
                aborted.set(true);
                return Response.accepted("abort-1");
            })
            .on("GET", "/tasks/abort-1", Response.json(200, taskJson("abort-1", "success", "null")));

        var task = runFast().build();
        var executor = Executors.newSingleThreadExecutor();
        try {
            var future = executor.submit(() -> task.run(runContext()));
            assertThat(waiting.await(10, TimeUnit.SECONDS), is(true));

            task.kill();
            task.kill();

            var e = assertThrows(ExecutionException.class, () -> future.get(10, TimeUnit.SECONDS));
            assertThat(e.getCause(), instanceOf(IllegalStateException.class));
            assertThat(e.getCause().getMessage(), anyOf(containsString("interrupted"), containsString("Killed")));
            assertThat(stub.requests("POST", "/tasks/bk-1/actions/abort"), hasSize(1));
            assertThat(stub.requests("POST", "/tasks/t-run/actions/abort"), hasSize(0));
        } finally {
            executor.shutdownNow();
        }
    }

    private static final String REFUSED_ABORT = taskJson(
        "abort-1", "failure", "{\"code\":5,\"message\":\"forbidden operation: abort\",\"data\":{\"operation\":\"abort\",\"reason\":\"this task cannot be aborted\"}}"
    );

    // runs the task on another thread until `waiting` fires, kills it, and returns the failure it ends with
    private Throwable killWhileRunning(RunBackupJob task, CountDownLatch waiting) throws Exception {
        return killWhileRunning(task, waiting, runContext());
    }

    private Throwable killWhileRunning(RunBackupJob task, CountDownLatch waiting, RunContext runContext) throws Exception {
        var executor = Executors.newSingleThreadExecutor();
        try {
            var future = executor.submit(() -> task.run(runContext));
            assertThat(waiting.await(10, TimeUnit.SECONDS), is(true));

            task.kill();

            var e = assertThrows(ExecutionException.class, () -> future.get(10, TimeUnit.SECONDS));
            return e.getCause();
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void kill_on_the_backup_log_path_stops_the_wait_and_asks_xo_to_abort_the_run_task_found_by_its_run_job_id() throws Exception {
        scheduleRunTask();
        var waiting = new CountDownLatch(1);
        stub.on("GET", "/tasks", request -> request.query().contains("runJobId")
                ? Response.json(200, "[{\"id\":\"bk-1\",\"status\":\"pending\",\"start\":3004,\"properties\":{\"name\":\"backup run\",\"runJobId\":\"3000\"}}]")
                : Response.json(200, "[]"))
            .on("GET", "/backup-logs", Response.json(200, "[" + backupLog("pending", null) + "]"))
            .on("GET", "/backup-logs/3000", request -> {
                waiting.countDown();
                return Response.json(200, backupLog("pending", null));
            })
            .on("POST", "/tasks/bk-1/actions/abort", Response.accepted("abort-1"))
            .on("GET", "/tasks/abort-1", Response.json(200, REFUSED_ABORT));

        var failure = killWhileRunning(runFast().build(), waiting);

        assertThat(failure, instanceOf(IllegalStateException.class));
        assertThat(failure.getMessage(), containsString("Killed"));
        assertThat(failure.getMessage(), containsString("backup log '3000'"));
        assertThat(stub.requests("POST", "/tasks/bk-1/actions/abort"), hasSize(1));
        assertThat(URLDecoder.decode(stub.requests("GET", "/tasks").getLast().query(), StandardCharsets.UTF_8), containsString("filter=properties:(runJobId:3000)"));
        assertThat(stub.requests("POST", "/tasks/3000/actions/abort"), hasSize(0));
        assertThat(stub.requests("GET", "/tasks/abort-1"), hasSize(1));
    }

    @Test
    void kill_on_the_backup_log_path_does_not_fail_when_no_run_task_is_found() throws Exception {
        scheduleRunTask();
        var waiting = new CountDownLatch(1);
        stub.on("GET", "/tasks", Response.json(200, "[]"))
            .on("GET", "/backup-logs", Response.json(200, "[" + backupLog("pending", null) + "]"))
            .on("GET", "/backup-logs/3000", request -> {
                waiting.countDown();
                return Response.json(200, backupLog("pending", null));
            });

        var failure = killWhileRunning(runFast().build(), waiting);

        assertThat(failure.getMessage(), containsString("Killed"));
        assertThat(stub.requests("POST", "/tasks/3000/actions/abort"), hasSize(0));
    }

    @Test
    void kill_while_looking_for_the_backup_run_stops_the_lookup() throws Exception {
        scheduleRunTask();
        var waiting = new CountDownLatch(1);
        stub.on("GET", "/tasks", request -> {
                waiting.countDown();
                return Response.json(200, "[]");
            })
            .on("GET", "/backup-logs", Response.json(200, "[]"));

        var failure = killWhileRunning(run().backupLookupTimeout(prop(Duration.ofMinutes(5))).build(), waiting);

        assertThat(failure.getMessage(), containsString("Killed while looking for the backup run"));
    }

    @Test
    void kill_while_waiting_for_the_schedule_run_task_warns_once_that_the_backup_keeps_running() throws Exception {
        var waiting = new CountDownLatch(1);
        stub.on("POST", RUN, Response.accepted("t-run"))
            .on("GET", "/tasks/t-run", request -> {
                waiting.countDown();
                return Response.json(200, taskJson("t-run", "pending", "null"));
            })
            .on("POST", "/tasks/t-run/actions/abort", Response.accepted("abort-1"))
            .on("GET", "/tasks/abort-1", Response.json(200, taskJson("abort-1", "success", "null")));
        var logs = new CopyOnWriteArrayList<String>();

        var failure = killWhileRunning(runFast().build(), waiting, runContext(logs));

        assertThat(failure.getMessage(), containsString("Killed"));
        assertThat(logs.stream().filter(log -> log.startsWith("warn: ")).toList(), hasSize(1));
        var warning = logs.stream().filter(log -> log.startsWith("warn: ")).findFirst().orElseThrow();
        assertThat(warning, containsString("XO does not stop a backup once it has started"));
        assertThat(warning, containsString("keeps running on XO"));
        assertThat(warning, containsString("GetBackupLogs (filter `scheduleId:sched-1`)"));
        assertThat(logs.stream().anyMatch(log -> log.contains("accepted the request to abort task t-run")), is(true));
        assertThat(logs.stream().anyMatch(log -> log.contains("Aborted") || log.contains("Connection to Xen Orchestra failed")), is(false));
    }

    @Test
    void kill_stops_waiting_on_the_backup_task_even_when_xo_refuses_the_abort() throws Exception {
        scheduleRunTask();
        var waiting = new CountDownLatch(1);
        stub.on("GET", "/tasks", Response.json(200, "[" + backupTaskListItem("bk-1", 2000) + "]"))
            .on("GET", "/tasks/bk-1", request -> {
                waiting.countDown();
                return Response.json(200, backupTask("bk-1", "pending", null));
            })
            .on("POST", "/tasks/bk-1/actions/abort", Response.accepted("abort-1"))
            .on("GET", "/tasks/abort-1", Response.json(200, REFUSED_ABORT));

        var failure = killWhileRunning(runFast().build(), waiting);

        assertThat(failure.getMessage(), containsString("Killed: stopped waiting for Xen Orchestra task 'bk-1'"));
        assertThat(stub.requests("POST", "/tasks/bk-1/actions/abort"), hasSize(1));
    }

    // answers `status` for the first `failures` requests, then `answer`
    private static Function<XoStubServer.Request, Response> failing(int failures, int status, Function<XoStubServer.Request, Response> answer) {
        var requests = new AtomicInteger();
        return request -> requests.incrementAndGet() <= failures ? Response.json(status, "{\"error\":\"bad gateway\"}") : answer.apply(request);
    }

    private static Function<XoStubServer.Request, Response> ok(String body) {
        return request -> Response.json(200, body);
    }

    private RunBackupJob withShortOutage(RunBackupJob task) {
        task.outage(Duration.ofMillis(20), Duration.ofSeconds(20));
        return task;
    }

    @Test
    void run_backup_job_retries_an_outage_on_every_read_and_starts_the_schedule_once() throws Exception {
        stub.on("POST", RUN, Response.accepted("t-run"));
        var startReads = failing(2, 502, ok("{\"start\":1000}"));
        stub.on("GET", "/tasks/t-run", request -> request.query().contains("fields=start")
                ? startReads.apply(request)
                : Response.json(200, "{\"id\":\"t-run\",\"status\":\"success\",\"start\":1000,\"result\":null}"))
            .on("GET", "/tasks", failing(2, 502, ok("[]")))
            .on("GET", "/backup-logs", failing(2, 503, ok("[" + backupLog("pending", null) + "]")))
            .on("GET", "/backup-logs/3000", failing(2, 504, ok(backupLog("success", null))));

        var output = withShortOutage(runFast().build()).run(runContext());

        assertThat(output.getStatus(), is("success"));
        assertThat(output.getRunStart(), is(1000L));
        assertThat(output.getBackupLogId(), is("3000"));
        assertThat(stub.requests("POST", RUN), hasSize(1));
        assertThat(stub.requests("GET", "/backup-logs/3000"), hasSize(3));
        // a gateway error is retried, it does not widen the query
        var queries = stub.requests("GET", "/tasks").stream().map(r -> URLDecoder.decode(r.query(), StandardCharsets.UTF_8)).toList();
        assertThat(queries, hasSize(3));
        assertThat(queries, everyItem(containsString("properties:(scheduleId:sched-1)")));
    }

    @Test
    void run_backup_job_retries_the_read_of_the_failure_message() {
        scheduleRunTask();
        var reads = failing(2, 502, ok(backupTask("bk-1", "failure", "[{\"status\":\"failure\",\"result\":{\"message\":\"remote unreachable\"}}]")));
        stub.on("GET", "/tasks", Response.json(200, "[" + backupTaskListItem("bk-1", 2000) + "]"))
            .on("GET", "/tasks/bk-1", request -> request.query() == null ? reads.apply(request) : Response.json(200, backupTask("bk-1", "failure", null)));

        var e = assertThrows(IllegalStateException.class, () -> withShortOutage(runFast().build()).run(runContext()));

        assertThat(e.getMessage(), containsString("The backup of schedule sched-1 failed"));
        assertThat(e.getMessage(), containsString("remote unreachable"));
    }

    @Test
    void run_backup_job_still_says_the_backup_failed_when_the_failure_message_cannot_be_read() {
        scheduleRunTask();
        stub.on("GET", "/tasks", Response.json(200, "[" + backupTaskListItem("bk-1", 2000) + "]"))
            .on("GET", "/tasks/bk-1", request -> request.query() == null
                ? Response.json(500, "{\"error\":\"boom\"}")
                : Response.json(200, backupTask("bk-1", "failure", null)));

        var e = assertThrows(IllegalStateException.class, () -> withShortOutage(runFast().build()).run(runContext()));

        assertThat(e.getMessage(), containsString("The backup of schedule sched-1 failed"));
        assertThat(e.getMessage(), containsString("the error message could not be read"));
        assertThat(e.getMessage(), containsString("HTTP 500"));
    }

    @Test
    void run_backup_job_fails_at_once_on_an_error_that_is_no_outage() {
        scheduleRunTask();
        stub.on("GET", "/tasks", Response.json(403, "{\"error\":\"no\"}"));

        var e = assertThrows(IllegalStateException.class, () -> withShortOutage(runFast().build()).run(runContext()));

        assertThat(e.getMessage(), containsString("HTTP 403"));
        assertThat(stub.requests("GET", "/tasks"), hasSize(1));
    }

    @Test
    void run_backup_job_gives_up_after_the_tolerance_and_warns_against_starting_it_again() {
        scheduleRunTask();
        stub.on("GET", "/tasks", Response.json(502, "{\"error\":\"bad gateway\"}"));
        var task = runFast().build();
        task.outage(Duration.ofMillis(20), Duration.ofMillis(300));

        var e = assertThrows(IllegalStateException.class, () -> task.run(runContext()));

        assertThat(e.getMessage(), containsString("HTTP 502"));
        assertThat(e.getMessage(), containsString("Gave up after PT0.3S"));
        assertThat(e.getMessage(), containsString("may still be running on XO"));
        assertThat(e.getMessage(), containsString("before starting it again"));
        assertThat(stub.requests("POST", RUN), hasSize(1));
    }

    @Test
    void run_backup_job_never_retries_past_the_wait_timeout() {
        scheduleRunTask();
        stub.on("GET", "/tasks", Response.json(502, "{\"error\":\"bad gateway\"}"));
        var task = runFast().waitTimeout(prop(Duration.ofSeconds(2))).build();
        task.outage(Duration.ofSeconds(30), Duration.ofMinutes(5));
        var started = System.nanoTime();

        var e = assertThrows(IllegalStateException.class, () -> task.run(runContext()));

        assertThat(Duration.ofNanos(System.nanoTime() - started), lessThan(Duration.ofSeconds(10)));
        assertThat(e.getMessage(), containsString("wait timeout ran out"));
        assertThat(e.getMessage(), containsString("before starting it again"));
    }

    @Test
    void run_backup_job_does_not_count_an_outage_against_the_lookup_timeout() throws Exception {
        scheduleRunTask();
        var reads = new AtomicInteger();
        var outageEnd = new AtomicLong();
        // unreachable for 2.5 s, then no backup task yet on the first answer
        stub.on("GET", "/tasks", request -> {
                outageEnd.compareAndSet(0, System.nanoTime() + Duration.ofMillis(2500).toNanos());
                if (System.nanoTime() < outageEnd.get()) {
                    return Response.json(502, "{\"error\":\"bad gateway\"}");
                }
                return Response.json(200, reads.incrementAndGet() == 1 ? "[]" : "[" + backupTaskListItem("bk-1", 2000) + "]");
            })
            .on("GET", "/backup-logs", Response.json(200, "[]"))
            .on("GET", "/tasks/bk-1", Response.json(200, backupTask("bk-1", "success", null)));
        var task = run().backupLookupTimeout(prop(Duration.ofSeconds(2))).build();
        task.outage(Duration.ofMillis(100), Duration.ofSeconds(20));

        assertThat(task.run(runContext()).getBackupTaskId(), is("bk-1"));
    }

    @Test
    void kill_during_an_outage_pause_stops_the_run_at_once() throws Exception {
        scheduleRunTask();
        var waiting = new CountDownLatch(1);
        stub.on("GET", "/tasks", request -> {
            waiting.countDown();
            return Response.json(502, "{\"error\":\"bad gateway\"}");
        });
        var task = runFast().build();
        task.outage(Duration.ofSeconds(30), Duration.ofMinutes(5));

        var failure = killWhileRunning(task, waiting);

        assertThat(failure.getMessage(), containsString("Killed"));
        assertThat(failure.getMessage(), containsString("may still be running on XO"));
        assertThat(stub.requests("GET", "/tasks"), hasSize(1));
    }

    @Test
    void an_interrupt_during_an_outage_pause_is_not_retried() throws Exception {
        scheduleRunTask();
        var waiting = new CountDownLatch(1);
        stub.on("GET", "/tasks", request -> {
            waiting.countDown();
            return Response.json(502, "{\"error\":\"bad gateway\"}");
        });
        var task = runFast().build();
        task.outage(Duration.ofSeconds(30), Duration.ofMinutes(5));
        var failure = new AtomicReference<Throwable>();
        var runContext = runContext();
        var thread = Thread.ofPlatform().start(() -> {
            try {
                task.run(runContext);
            } catch (Exception e) {
                failure.set(e);
            }
        });
        assertThat(waiting.await(10, TimeUnit.SECONDS), is(true));

        thread.interrupt();

        assertThat(thread.join(Duration.ofSeconds(10)), is(true));
        assertThat(failure.get(), instanceOf(InterruptedException.class));
        assertThat(stub.requests("GET", "/tasks"), hasSize(1));
    }

    @Test
    void run_backup_job_reads_the_run_start_once_when_not_waiting() throws Exception {
        stub.on("POST", RUN, Response.accepted("t-run"))
            .on("GET", "/tasks/t-run", Response.json(502, "{\"error\":\"bad gateway\"}"));

        var output = run().waitForCompletion(prop(false)).build().run(runContext());

        assertThat(output.getRunStart(), nullValue());
        assertThat(stub.requests("GET", "/tasks/t-run"), hasSize(1));
    }

    @Test
    void list_backup_archives_without_repository_lists_every_repository() throws Exception {
        stub.on("GET", "/backup-repositories", Response.json(200, "[{\"id\":\"repo-1\"},{\"id\":\"repo-2\"}]"))
            .on("GET", "/backup-archives", Response.json(200, "[{\"id\":\"a\",\"backupRepository\":\"repo-2\"}]"));

        var output = ListBackupArchives.builder().id(id()).type(ListBackupArchives.class.getName()).url(prop(stub.url())).token(prop(TOKEN))
            .build().run(runContext());

        assertThat(output.getSize(), is(1));
        var query = queryOf("GET", "/backup-archives");
        assertThat(query, containsString("backup-repository=repo-1"));
        assertThat(query, containsString("backup-repository=repo-2"));
        assertThat(queryOf("GET", "/backup-repositories"), containsString("fields=id"));
    }

    @Test
    void list_backup_archives_without_any_repository_is_empty_and_calls_no_archive_endpoint() throws Exception {
        stub.on("GET", "/backup-repositories", Response.json(200, "[]"));

        var output = ListBackupArchives.builder().id(id()).type(ListBackupArchives.class.getName()).url(prop(stub.url())).token(prop(TOKEN))
            .build().run(runContext());

        assertThat(output.getSize(), is(0));
        assertThat(stub.requests("GET", "/backup-archives"), hasSize(0));
    }
}
