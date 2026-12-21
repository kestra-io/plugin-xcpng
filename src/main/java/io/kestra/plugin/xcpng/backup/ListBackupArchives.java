package io.kestra.plugin.xcpng.backup;

import io.kestra.core.models.annotations.Example;
import io.kestra.core.models.annotations.Plugin;
import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.property.Property;
import io.kestra.core.runners.RunContext;
import io.kestra.plugin.xcpng.AbstractXoList;
import io.kestra.plugin.xcpng.XoActions;
import io.kestra.plugin.xcpng.XoClient;
import io.kestra.plugin.xcpng.XoLists;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.ToString;
import lombok.experimental.SuperBuilder;
import org.apache.commons.lang3.StringUtils;

import java.util.List;
import java.util.Map;

@SuperBuilder
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
@Schema(
    title = "List backup archives",
    description = """
        Lists the VM backup archives found on the backup repositories, optionally only on some of them. Without `fields`, `id`, `backupRepository`, `mode`, `size`, `timestamp` and `vm` are returned. \
        XO reads the repositories to build this list, so it can be slow on large repositories: narrow it with `backupRepository` or `filter`.

        Required XO permission: read access to the backup repositories."""
)
@Plugin(
    examples = {
        @Example(
            title = "List the archives of one backup repository",
            full = true,
            code = """
                id: xcpng_list_backup_archives
                namespace: company.team

                tasks:
                  - id: list
                    type: io.kestra.plugin.xcpng.backup.ListBackupArchives
                    url: https://xo.example.org
                    token: "{{ secret('XO_TOKEN') }}"
                    backupRepository:
                      - 7ac3c3a6-3f6a-4f7a-9d0e-2f1f0a1b2c3d
                    limit: 50
                """
        )
    }
)
public class ListBackupArchives extends AbstractXoList {
    @Schema(
        title = "Backup repository",
        description = """
            Ids of the backup repositories to read, as a YAML list. Defaults to every repository: XO answers an empty list when none is given, so the task looks the repositories up first."""
    )
    @PluginProperty(group = "processing")
    private Property<List<String>> backupRepository;

    @Override
    protected String collectionPath() {
        return "/backup-archives";
    }

    @Override
    protected String defaultFields() {
        return "id,backupRepository,mode,size,timestamp,vm";
    }

    @Override
    protected Object fetch(RunContext runContext, XoClient client, String fields, String filter, Double limit) throws Exception {
        var rRepositories = XoLists.render(runContext, backupRepository, String.class, "backupRepository");
        // without `backup-repository` a real XO lists nothing
        var repositories = rRepositories.isEmpty() ? allRepositoryIds(client) : rRepositories;
        if (repositories.isEmpty()) {
            runContext.logger().info("Xen Orchestra has no backup repository, so there is no archive to list");
            return List.of();
        }
        var response = client.backupArchives().getBackupArchives(repositories, fields, false, false, filter, limit);
        return response == null ? null : response.getActualInstance();
    }

    private static List<String> allRepositoryIds(XoClient client) throws Exception {
        return XoActions.getCollection(client, "/backup-repositories", "id", null, null).stream()
            .map(repository -> repository instanceof Map<?, ?> map ? String.valueOf(map.get("id")) : StringUtils.substringAfterLast(String.valueOf(repository), "/"))
            .toList();
    }
}
