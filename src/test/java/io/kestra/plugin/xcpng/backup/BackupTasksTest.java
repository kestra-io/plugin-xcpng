package io.kestra.plugin.xcpng.backup;

import io.kestra.core.models.tasks.common.FetchType;
import io.kestra.plugin.xcpng.AbstractXoStubTest;
import io.kestra.plugin.xcpng.XoStubServer.Response;
import org.junit.jupiter.api.Test;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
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

    @Test
    void list_backup_archives_without_repository_sends_no_repository_filter() throws Exception {
        stub.on("GET", "/backup-archives", Response.json(200, "[]"));

        var output = ListBackupArchives.builder().id(id()).type(ListBackupArchives.class.getName()).url(prop(stub.url())).token(prop(TOKEN))
            .build().run(runContext());

        assertThat(output.getSize(), is(0));
        assertThat(queryOf("GET", "/backup-archives"), not(containsString("backup-repository")));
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

    @Test
    void run_backup_job_waits_for_the_xo_task() throws Exception {
        stub.on("POST", RUN, Response.accepted("t-backup"))
            .on("GET", "/tasks/t-backup", Response.json(200, taskJson("t-backup", "success", "null")));

        var output = run().build().run(runContext());

        assertThat(output.getTaskId(), is("t-backup"));
        assertThat(output.getStatus(), is("success"));
        assertThat(stub.requests("GET", "/tasks/t-backup").getFirst().query(), containsString("wait=true"));
    }

    @Test
    void run_backup_job_falls_back_to_the_location_header() throws Exception {
        stub.on("POST", RUN, new Response(202, "", Map.of("Location", "/rest/v0/tasks/t-loc")))
            .on("GET", "/tasks/t-loc", Response.json(200, taskJson("t-loc", "success", "null")));

        assertThat(run().build().run(runContext()).getTaskId(), is("t-loc"));
    }

    @Test
    void run_backup_job_fails_with_the_xo_error_message() {
        stub.on("POST", RUN, Response.accepted("t-backup"))
            .on("GET", "/tasks/t-backup", Response.json(200, taskJson("t-backup", "failure", "{\"message\":\"remote unreachable\"}")));

        var e = assertThrows(IllegalStateException.class, () -> run().build().run(runContext()));

        assertThat(e.getMessage(), containsString("'t-backup'"));
        assertThat(e.getMessage(), containsString("remote unreachable"));
    }

    @Test
    void run_backup_job_times_out_and_leaves_the_xo_task_running() {
        stub.on("POST", RUN, Response.accepted("t-backup"))
            .on("GET", "/tasks/t-backup", Response.json(200, taskJson("t-backup", "pending", "null")));

        var e = assertThrows(IllegalStateException.class, () -> run().waitTimeout(prop(Duration.ofSeconds(1))).build().run(runContext()));

        assertThat(e.getMessage(), containsString("Timed out"));
        assertThat(stub.requests("POST", "/tasks/t-backup/actions/abort"), hasSize(0));
    }

    @Test
    void run_backup_job_returns_immediately_when_not_waiting() throws Exception {
        stub.on("POST", RUN, Response.accepted("t-backup"));

        var output = run().waitForCompletion(prop(false)).build().run(runContext());

        assertThat(output.getStatus(), is("pending"));
        assertThat(stub.requests("GET", "/tasks/t-backup"), hasSize(0));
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
        var aborted = new AtomicBoolean();
        var waiting = new CountDownLatch(1);
        stub.on("POST", RUN, Response.accepted("t-backup"))
            .on("GET", "/tasks/t-backup", request -> {
                waiting.countDown();
                return Response.json(200, taskJson("t-backup", aborted.get() ? "interrupted" : "pending", "null"));
            })
            .on("POST", "/tasks/t-backup/actions/abort", request -> {
                aborted.set(true);
                return Response.accepted("t-backup");
            });

        var task = run().build();
        var executor = Executors.newSingleThreadExecutor();
        try {
            var future = executor.submit(() -> task.run(runContext()));
            assertThat(waiting.await(10, TimeUnit.SECONDS), is(true));

            task.kill();

            var e = assertThrows(ExecutionException.class, () -> future.get(10, TimeUnit.SECONDS));
            assertThat(e.getCause(), instanceOf(IllegalStateException.class));
            assertThat(e.getCause().getMessage(), containsString("interrupted"));
            assertThat(stub.requests("POST", "/tasks/t-backup/actions/abort"), hasSize(1));
        } finally {
            executor.shutdownNow();
        }
    }
}
