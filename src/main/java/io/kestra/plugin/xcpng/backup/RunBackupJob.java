package io.kestra.plugin.xcpng.backup;

import com.fasterxml.jackson.annotation.JsonIgnore;
import io.kestra.core.models.annotations.Example;
import io.kestra.core.models.annotations.Plugin;
import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.RunnableTask;
import io.kestra.core.runners.RunContext;
import io.kestra.plugin.xcpng.AbstractXoAsyncTask;
import io.kestra.plugin.xcpng.XoActions;
import io.kestra.plugin.xcpng.XoClient;
import io.kestra.plugin.xcpng.XoErrors;
import io.kestra.plugin.xcpng.XoReads;
import io.kestra.plugin.xcpng.XoTaskOutput;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import lombok.AccessLevel;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.ToString;
import lombok.experimental.SuperBuilder;
import org.slf4j.Logger;
import tech.vates.xenorchestra.client.ApiClient;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

@SuperBuilder
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
@Schema(
    title = "Run a backup job",
    description = """
        Runs the backup job attached to a schedule, as XO does when the schedule fires. XO runs a job through one of its schedules, so the input is the `scheduleId`, not the job id. \
        Find it in the XO schedule list (`GET /rest/v0/schedules`) or in the schedule URL of the XO web UI.

        XO answers the schedule run with a task that always succeeds once the job is started: the backup itself is a second XO task (`backup run`). With `waitForCompletion` (default), \
        this task waits for that backup task, or for the backup log of the schedule when no such task is found, and fails with XO's message when the backup fails. `taskId` is the schedule run task, \
        `backupTaskId` or `backupLogId` identify the backup, and `status` is the backup status.

        Once the schedule is started, an XO that is unreachable or answers `502`, `503` or `504` is retried for up to 5 minutes in a row, never beyond `waitTimeout`. The call that starts the schedule is never sent again. \
        If the task gives up, the backup may still be running on XO: check it with `GetBackupLogs` before starting it again, for example with a flow `retry`.

        With `waitForCompletion: false`, only the schedule run task id is returned and its status is `pending`: it says nothing about the backup. Read the outcome later with `GetBackupLogs` \
        because `WaitForTask` on that `taskId` only waits for the schedule run task. To get this run's log, filter on `scheduleId:<id>` and on a `start` not before the moment you started it, for example `start:>={{ outputs.<task>.runStart }}`: `runStart` is XO's own start time of this run, so there is no clock skew between Kestra and XO. This keeps only the runs started by this one, provided no other run of the schedule overlaps it. \
        Backups often take longer than other actions, so `waitTimeout` defaults to 2 hours. Killing the Kestra task stops it and asks XO to abort, but XO records the request without stopping a running backup, which keeps running on XO: read its outcome with `GetBackupLogs`.

        Required XO permission: the right to run the backup job and its schedule."""
)
@Plugin(
    examples = {
        @Example(
            title = "Run a backup and alert on failure",
            full = true,
            code = """
                id: xcpng_nightly_backup
                namespace: company.team

                triggers:
                  - id: nightly
                    type: io.kestra.plugin.core.trigger.Schedule
                    cron: "0 2 * * *"

                tasks:
                  - id: backup
                    type: io.kestra.plugin.xcpng.backup.RunBackupJob
                    url: https://xo.example.org
                    token: "{{ secret('XO_TOKEN') }}"
                    scheduleId: 3d7a0a1e-8a43-4a63-b1d3-5b8e3f0a9c11
                    waitTimeout: PT4H

                errors:
                  - id: alert
                    type: io.kestra.plugin.slack.SlackIncomingWebhook
                    url: "{{ secret('SLACK_WEBHOOK') }}"
                    payload: |
                      {
                        "text": "Nightly XCP-ng backup failed in execution {{ execution.id }}"
                      }
                """
        ),
        @Example(
            title = "Start a backup without waiting, then read the log of that run",
            full = true,
            code = """
                id: xcpng_backup_then_logs
                namespace: company.team

                tasks:
                  - id: backup
                    type: io.kestra.plugin.xcpng.backup.RunBackupJob
                    url: https://xo.example.org
                    token: "{{ secret('XO_TOKEN') }}"
                    scheduleId: 3d7a0a1e-8a43-4a63-b1d3-5b8e3f0a9c11
                    waitForCompletion: false

                  - id: pause
                    type: io.kestra.plugin.core.flow.Sleep
                    duration: PT30S

                  - id: logs
                    type: io.kestra.plugin.xcpng.backup.GetBackupLogs
                    url: https://xo.example.org
                    token: "{{ secret('XO_TOKEN') }}"
                    filter: "scheduleId:3d7a0a1e-8a43-4a63-b1d3-5b8e3f0a9c11 start:>={{ outputs.backup.runStart }}"
                    fields:
                      - id
                      - status
                      - start
                      - end
                    fetchType: FETCH_ONE

                  - id: latest
                    type: io.kestra.plugin.core.log.Log
                    message: "Backup log of this run: {{ outputs.logs.item }}"
                """
        )
    }
)
public class RunBackupJob extends AbstractXoAsyncTask implements RunnableTask<RunBackupJob.Output> {
    private static final Duration LOOKUP_PAUSE = Duration.ofSeconds(1);
    private static final Duration LOG_POLL_PAUSE = Duration.ofSeconds(2);
    private static final Outage DEFAULT_OUTAGE = new Outage(XoReads.DEFAULT_PAUSE, XoReads.DEFAULT_TOLERANCE);

    private record Outage(Duration firstPause, Duration tolerance) {
    }

    // only tests shorten the pauses and the tolerance of an outage
    @JsonIgnore
    @Getter(AccessLevel.NONE)
    @EqualsAndHashCode.Exclude
    @ToString.Exclude
    private final transient AtomicReference<Outage> outage = new AtomicReference<>(DEFAULT_OUTAGE);

    void outage(Duration firstPause, Duration tolerance) {
        outage.set(new Outage(firstPause, tolerance));
    }

    @Schema(
        title = "Schedule id",
        description = """
            Id of the XO schedule whose backup job to run."""
    )
    @NotNull
    @PluginProperty(group = "main")
    private Property<String> scheduleId;

    @Schema(
        title = "Backup lookup timeout",
        description = """
            How long to look for the backup run once the schedule has been started, when `waitForCompletion` is `true`. XO answers the schedule run before the backup has a log, \
            so on a slow XO raise it. The time XO cannot be reached is not counted against it. It is counted inside `waitTimeout`. Defaults to 30 seconds."""
    )
    @PluginProperty(group = "advanced")
    private Property<Duration> backupLookupTimeout;

    @Override
    protected Duration defaultWaitTimeout() {
        return Duration.ofHours(2);
    }

    @Override
    public Output run(RunContext runContext) throws Exception {
        var rScheduleId = runContext.render(scheduleId).as(String.class).orElseThrow(() -> new IllegalArgumentException("'scheduleId' is required"));
        var rLookup = runContext.render(backupLookupTimeout).as(Duration.class).orElse(Duration.ofSeconds(30));
        var rWait = runContext.render(getWaitForCompletion()).as(Boolean.class).orElse(true);
        var rTimeout = renderedWaitTimeout(runContext);
        var deadline = System.nanoTime() + rTimeout.toNanos();
        var postedAt = System.currentTimeMillis();
        var logger = runContext.logger();

        try (var client = connect(runContext)) {
            // the SDK's runSchedule would drop the Location fallback for the task id
            var taskId = XoActions.postForTaskId(client, "run schedule " + rScheduleId, "/schedules/" + ApiClient.urlEncode(rScheduleId) + "/actions/run", null);
            var action = await(runContext, client, taskId);

            // XO's own clock: the backup task and log are dated by XO, and a Kestra clock ahead of it would hide them
            var outageSettings = outage.get();
            var reads = new XoReads(logger, this::killRequested, deadline, outageSettings.firstPause(), outageSettings.tolerance(),
                "The schedule " + rScheduleId + " was started and its backup may still be running on XO: check it with GetBackupLogs (filter `scheduleId:" + rScheduleId + "`) before starting it again.");
            // without waiting there is nothing to protect: a single attempt, so that the task still returns at once
            var xoRunStart = readRunStart(client, taskId, rWait ? reads : null, logger);
            if (!rWait) {
                return Output.builder().taskId(action.taskId()).status(action.status()).runStart(xoRunStart).build();
            }
            var runStart = xoRunStart != null ? xoRunStart : postedAt - 5000;

            var lookupStart = System.nanoTime();
            var lostBefore = reads.lost();
            while (true) {
                failIfKilled("while looking for the backup run of schedule " + rScheduleId + ": the backup may keep running on XO");
                var backupTask = reads.read("find the backup run of schedule " + rScheduleId, timeout -> BackupRuns.findTask(client, rScheduleId, runStart, timeout));
                if (backupTask.isPresent()) {
                    logger.info("Backup run task {} found for schedule {}", backupTask.get(), rScheduleId);
                    return waitForBackupTask(runContext, client, reads, action.taskId(), backupTask.get(), rScheduleId, remaining(deadline), xoRunStart);
                }
                var backupLog = reads.read("find the backup log of schedule " + rScheduleId, timeout -> BackupRuns.findLog(client, rScheduleId, runStart, timeout));
                if (backupLog.isPresent()) {
                    var logId = String.valueOf(backupLog.get().get("id"));
                    logger.info("No backup run task found yet, following backup log {} of schedule {}", logId, rScheduleId);
                    return waitForBackupLog(client, reads, logger, action.taskId(), logId, rScheduleId, deadline, xoRunStart);
                }
                // an outage does not use up the lookup window, `waitTimeout` still bounds it
                var lookupDeadline = Math.min(lookupStart + rLookup.plus(reads.lost().minus(lostBefore)).toNanos(), deadline);
                if (System.nanoTime() >= lookupDeadline) {
                    throw new IllegalStateException(
                        "The schedule " + rScheduleId + " was started (XO task '" + taskId + "') but no backup run task or backup log for it appeared within " + rLookup
                            + ", so its outcome is unknown and it may still be running on XO. Check it with GetBackupLogs (filter `scheduleId:" + rScheduleId + "`) before starting it again, or raise 'backupLookupTimeout'."
                    );
                }
                Thread.sleep(LOOKUP_PAUSE.toMillis());
            }
        } catch (Exception e) {
            if (killRequested()) {
                logger.warn(
                    "Killed: XO does not stop a backup once it has started, so the backup of schedule {} keeps running on XO. Read its outcome with GetBackupLogs (filter `scheduleId:{}`).",
                    rScheduleId, rScheduleId
                );
            }
            throw e;
        }
    }

    private Output waitForBackupTask(RunContext runContext, XoClient client, XoReads reads, String actionTaskId, String backupTaskId, String rScheduleId, Duration remaining, Long runStart) throws Exception {
        var ended = awaitEnded(runContext, client, backupTaskId, remaining);
        if (!"success".equals(ended.status())) {
            String message;
            try {
                var task = reads.read("get task " + backupTaskId, timeout -> XoActions.getObject(client, "/tasks/" + ApiClient.urlEncode(backupTaskId), timeout));
                message = BackupRuns.failureMessage(task).orElse(null);
            } catch (IllegalStateException e) {
                // the backup is known to have failed: say so even without XO's reason
                message = "the error message could not be read, read the backup log with GetBackupLogs (" + e.getMessage() + ")";
            }
            throw backupFailed("backup run task '" + backupTaskId + "'", rScheduleId, ended.status(), message);
        }
        return Output.builder().taskId(actionTaskId).status(ended.status()).runStart(runStart).backupTaskId(backupTaskId).build();
    }

    private Output waitForBackupLog(XoClient client, XoReads reads, Logger logger, String actionTaskId, String logId, String rScheduleId, long deadline, Long runStart) throws Exception {
        // a log id is not a task id: the `backup run` task to abort is found through its `runJobId`
        onKill(() -> abortBackupRun(client, logId, logger));
        try {
            // the lookup only holds the summary: the full log carries the nested tasks the failure message comes from
            var current = readLog(client, reads, logId);
            while ("pending".equals(current.get("status"))) {
                failIfKilled("while waiting for backup log '" + logId + "' of schedule " + rScheduleId + ": the backup may keep running on XO");
                if (System.nanoTime() >= deadline) {
                    throw new IllegalStateException("Timed out waiting for backup log '" + logId + "' of schedule " + rScheduleId + ": the backup is still running on XO. Read it later with GetBackupLogs, and check it before starting it again.");
                }
                Thread.sleep(LOG_POLL_PAUSE.toMillis());
                current = readLog(client, reads, logId);
            }
            var status = String.valueOf(current.get("status"));
            if (!"success".equals(status)) {
                throw backupFailed("backup log '" + logId + "'", rScheduleId, status, BackupRuns.failureMessage(current).orElse(null));
            }
            return Output.builder().taskId(actionTaskId).status(status).runStart(runStart).backupLogId(logId).build();
        } finally {
            clearOnKill();
        }
    }

    private void failIfKilled(String where) {
        if (killRequested()) {
            throw new IllegalStateException("Killed " + where);
        }
    }

    private static Map<String, Object> readLog(XoClient client, XoReads reads, String logId) throws InterruptedException {
        return reads.read("get backup log " + logId, timeout -> XoActions.getObject(client, "/backup-logs/" + ApiClient.urlEncode(logId), timeout));
    }

    private static void abortBackupRun(XoClient client, String logId, Logger logger) {
        try {
            var backupTask = BackupRuns.findTaskOfLog(client, logId);
            if (backupTask.isPresent()) {
                abort(client, backupTask.get(), logger);
            } else {
                logger.warn("No backup run task found for backup log {}: the backup keeps running on XO", logId);
            }
        } catch (Exception e) {
            logger.warn("Could not find the backup run task of backup log {} to abort it: {}", logId, e.getMessage());
        }
    }

    // best effort: `reads` waits an outage out, null makes a single attempt
    private Long readRunStart(XoClient client, String taskId, XoReads reads, Logger logger) throws InterruptedException {
        try {
            var path = "/tasks/" + ApiClient.urlEncode(taskId) + "?fields=start";
            var task = reads == null
                ? XoActions.getObject(client, path)
                : reads.read("get task " + taskId, timeout -> XoActions.getObject(client, path, timeout));
            return task.get("start") instanceof Number start ? start.longValue() : null;
        } catch (InterruptedException e) {
            throw e;
        } catch (Exception e) {
            failIfKilled("while reading the run of task '" + taskId + "': the backup may keep running on XO");
            logger.warn("Cannot read the XO start time of task {} ({}): `runStart` is left empty", taskId, e.getMessage());
            return null;
        }
    }

    private static IllegalStateException backupFailed(String what, String rScheduleId, String status, String message) {
        return new IllegalStateException(
            "The backup of schedule " + rScheduleId + " failed: " + what + " ended with status '" + status + "': "
                + XoErrors.withXapiHint(message != null ? message : "no error message reported by XO, read the backup log with GetBackupLogs")
        );
    }

    private static Duration remaining(long deadline) {
        var left = Duration.ofNanos(deadline - System.nanoTime());
        return left.isNegative() ? Duration.ZERO : left;
    }

    @SuperBuilder
    @Getter
    public static class Output extends XoTaskOutput {
        @Schema(
            title = "Backup run task id",
            description = """
                Id of the XO `backup run` task that did the backup. Empty when `waitForCompletion` is `false`, or when the outcome was read from the backup log."""
        )
        private final String backupTaskId;

        @Schema(
            title = "Run start on XO",
            description = """
                XO's start time of the schedule run, in epoch milliseconds, on XO's clock. Use it to select this run's backup log, for example `start:>={{ outputs.<task>.runStart }}` in a `GetBackupLogs` filter. Empty when XO's task could not be read."""
        )
        private final Long runStart;

        @Schema(
            title = "Backup log id",
            description = """
                Id of the backup log, set when the outcome was read from the backup log. Read other logs with `GetBackupLogs`."""
        )
        private final String backupLogId;
    }
}
