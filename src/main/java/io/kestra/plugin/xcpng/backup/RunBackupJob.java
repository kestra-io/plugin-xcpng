package io.kestra.plugin.xcpng.backup;

import io.kestra.core.models.annotations.Example;
import io.kestra.core.models.annotations.Plugin;
import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.RunnableTask;
import io.kestra.core.runners.RunContext;
import io.kestra.plugin.xcpng.AbstractXoAsyncTask;
import io.kestra.plugin.xcpng.XoActions;
import io.kestra.plugin.xcpng.XoTaskOutput;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.ToString;
import lombok.experimental.SuperBuilder;
import tech.vates.xenorchestra.client.ApiClient;

import java.time.Duration;

@SuperBuilder
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
@Schema(
    title = "Run a backup job",
    description = """
        Runs the backup job attached to a schedule, as XO does when the schedule fires, and waits for the XO task. XO runs a job through one of its schedules, so the input is the `scheduleId`, not the job id. \
        Find it in the XO schedule list (`GET /rest/v0/schedules`) or in the schedule URL of the XO web UI. The task fails when the XO task fails; use `GetBackupLogs` with the `jobId` to read what happened per VM. \
        Backups often take longer than other actions, so `waitTimeout` defaults to 2 hours. Killing the Kestra task asks XO to abort the backup.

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
            title = "Run a backup without waiting, then read its logs",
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

                  - id: wait
                    type: io.kestra.plugin.xcpng.task.WaitForTask
                    url: https://xo.example.org
                    token: "{{ secret('XO_TOKEN') }}"
                    taskId: "{{ outputs.backup.taskId }}"
                    waitTimeout: PT4H

                  - id: logs
                    type: io.kestra.plugin.xcpng.backup.GetBackupLogs
                    url: https://xo.example.org
                    token: "{{ secret('XO_TOKEN') }}"
                    filter: "status:failure"
                    limit: 5
                """
        )
    }
)
public class RunBackupJob extends AbstractXoAsyncTask implements RunnableTask<XoTaskOutput> {
    @Schema(title = "Schedule id", description = "Id of the XO schedule whose backup job to run.")
    @NotNull
    @PluginProperty(group = "main")
    private Property<String> scheduleId;

    @Override
    protected Duration defaultWaitTimeout() {
        return Duration.ofHours(2);
    }

    @Override
    public XoTaskOutput run(RunContext runContext) throws Exception {
        var rScheduleId = runContext.render(scheduleId).as(String.class).orElseThrow(() -> new IllegalArgumentException("'scheduleId' is required"));

        var client = connect(runContext);
        // the SDK's runSchedule would drop the Location fallback for the task id
        var taskId = XoActions.postForTaskId(client, "run schedule " + rScheduleId, "/schedules/" + ApiClient.urlEncode(rScheduleId) + "/actions/run", null);
        var result = await(runContext, client, taskId);

        return XoTaskOutput.builder().taskId(result.taskId()).status(result.status()).build();
    }
}
