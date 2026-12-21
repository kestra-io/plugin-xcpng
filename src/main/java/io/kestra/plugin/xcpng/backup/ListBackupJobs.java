package io.kestra.plugin.xcpng.backup;

import io.kestra.core.models.annotations.Example;
import io.kestra.core.models.annotations.Plugin;
import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.property.Property;
import io.kestra.core.runners.RunContext;
import io.kestra.plugin.xcpng.AbstractXoList;
import io.kestra.plugin.xcpng.XoActions;
import io.kestra.plugin.xcpng.XoClient;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Builder;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.ToString;
import lombok.experimental.SuperBuilder;
import org.apache.commons.lang3.StringUtils;

@SuperBuilder
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
@Schema(
    title = "List backup jobs",
    description = """
        Lists the backup jobs defined in Xen Orchestra, of one `jobType` or all of them. Without `fields`, `id`, `name`, `type` and `mode` are returned. A `jobType` other than `ALL` is added to your `filter` as an XO `type` filter.

        Required XO permission: read access to the backup jobs."""
)
@Plugin(
    examples = {
        @Example(
            title = "List the VM backup jobs",
            full = true,
            code = """
                id: xcpng_list_backup_jobs
                namespace: company.team

                tasks:
                  - id: list
                    type: io.kestra.plugin.xcpng.backup.ListBackupJobs
                    url: https://xo.example.org
                    token: "{{ secret('XO_TOKEN') }}"
                    jobType: VM
                    fields:
                      - id
                      - name
                      - mode
                """
        )
    }
)
public class ListBackupJobs extends AbstractXoList {
    public enum JobType {
        VM,
        MIRROR,
        METADATA,
        ALL
    }

    @Schema(
        title = "Backup job type",
        description = """
            `VM` for VM backup jobs, `MIRROR` for mirror backup jobs, `METADATA` for XO and pool metadata backup jobs, or `ALL` (default) for every job."""
    )
    @Builder.Default
    @PluginProperty(group = "processing")
    private Property<JobType> jobType = Property.ofValue(JobType.ALL);

    @Override
    protected String collectionPath() {
        return "/backup-jobs";
    }

    @Override
    protected String defaultFields() {
        return "id,name,type,mode";
    }

    // XO live filter: terms are ANDed, and `type` is matched as a substring so it is anchored (`backup` is inside `mirrorBackup`)
    @Override
    protected String effectiveFilter(RunContext runContext, String renderedFilter) throws Exception {
        var xoType = switch (runContext.render(jobType).as(JobType.class).orElse(JobType.ALL)) {
            case VM -> "backup";
            case MIRROR -> "mirrorBackup";
            case METADATA -> "metadataBackup";
            case ALL -> null;
        };
        if (xoType == null) {
            return renderedFilter;
        }
        var byType = "type:/^" + xoType + "$/";
        return StringUtils.isBlank(renderedFilter) ? byType : byType + " (" + renderedFilter + ")";
    }

    // the SDK's union model for /backup-jobs matches no variant ("no match found"), so it is read as raw JSON
    @Override
    protected Object fetch(RunContext runContext, XoClient client, String fields, String filter, Double limit) throws Exception {
        return XoActions.getCollection(client, "/backup-jobs", fields, filter, limit);
    }
}
