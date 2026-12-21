package io.kestra.plugin.xcpng.backup;

import io.kestra.core.models.annotations.Example;
import io.kestra.core.models.annotations.Plugin;
import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.property.Property;
import io.kestra.core.runners.RunContext;
import io.kestra.plugin.xcpng.AbstractXoList;
import io.kestra.plugin.xcpng.XoActions;
import io.kestra.plugin.xcpng.XoClient;
import io.kestra.plugin.xcpng.XoErrors;
import io.kestra.plugin.xcpng.XoItems;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.ToString;
import lombok.experimental.SuperBuilder;
import tech.vates.xenorchestra.client.ApiClient;

import java.util.List;

@SuperBuilder
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
@Schema(
    title = "Get backup logs",
    description = """
        Reads one backup log by `logId`, or lists backup logs with `filter`, `fields` and `limit`. A log has a `status` (`success`, `failure`, `skipped`, `interrupted`, `pending`), \
        the `jobId` that produced it, and in the full log the nested `tasks` with the outcome per VM and per step. Without `fields`, a list returns `id`, `jobId`, `message`, `status`, `start` and `end`; \
        add `tasks` or `infos` when you need the detail.

        With `logId`, the log is returned in `item` and `size` is `1`, whatever `fetchType` is. Without `logId`, the usual `fetchType` rules apply.

        Required XO permission: read access to the backup logs."""
)
@Plugin(
    examples = {
        @Example(
            title = "List the failed backup runs",
            full = true,
            code = """
                id: xcpng_failed_backup_logs
                namespace: company.team

                tasks:
                  - id: logs
                    type: io.kestra.plugin.xcpng.backup.GetBackupLogs
                    url: https://xo.example.org
                    token: "{{ secret('XO_TOKEN') }}"
                    filter: "status:failure"
                    fields:
                      - id
                      - jobId
                      - status
                      - start
                      - end
                    limit: 20
                """
        ),
        @Example(
            title = "Read one backup log with its per-VM tasks",
            full = true,
            code = """
                id: xcpng_backup_log
                namespace: company.team

                tasks:
                  - id: log
                    type: io.kestra.plugin.xcpng.backup.GetBackupLogs
                    url: https://xo.example.org
                    token: "{{ secret('XO_TOKEN') }}"
                    logId: "1700000000000"
                """
        )
    }
)
public class GetBackupLogs extends AbstractXoList {
    @Schema(
        title = "Backup log id",
        description = """
            Id of one backup log. When set, `filter`, `fields` and `limit` are ignored and the whole log is returned."""
    )
    @PluginProperty(group = "main")
    private Property<String> logId;

    @Override
    protected String collectionPath() {
        return "/backup-logs";
    }

    @Override
    protected String defaultFields() {
        return "id,jobId,message,status,start,end";
    }

    @Override
    public ListOutput run(RunContext runContext) throws Exception {
        var rLogId = runContext.render(logId).as(String.class).orElse(null);
        if (rLogId == null) {
            return super.run(runContext);
        }

        try (var client = connect(runContext)) {
            var log = XoErrors.call("get backup log " + rLogId, () -> XoActions.getObject(client, "/backup-logs/" + ApiClient.urlEncode(rLogId)));
            var item = XoItems.toItems(List.of(log), client.apiClient().getObjectMapper()).getFirst();
            return ListOutput.builder().size(1).item(item).build();
        }
    }

    // the SDK model cannot hold the nested `tasks` of a log ("no match found"), so logs are read as raw JSON
    @Override
    protected Object fetch(RunContext runContext, XoClient client, String fields, String filter, Double limit) throws Exception {
        return XoActions.getCollection(client, "/backup-logs", fields, filter, limit);
    }
}
