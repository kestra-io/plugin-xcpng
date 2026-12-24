package io.kestra.plugin.xcpng;

import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.Output;
import io.kestra.core.models.tasks.RunnableTask;
import io.kestra.core.models.tasks.common.FetchType;
import io.kestra.core.runners.RunContext;
import io.kestra.core.serializers.FileSerde;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Builder;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.ToString;
import lombok.experimental.SuperBuilder;
import org.apache.commons.lang3.StringUtils;
import tech.vates.xenorchestra.client.ApiException;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@SuperBuilder
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
public abstract class AbstractXoList extends AbstractXoTask implements RunnableTask<AbstractXoList.ListOutput> {
    private static final int MAX_LIMIT = 100000;
    private static final int DEFAULT_LIMIT = 1000;

    @Schema(
        title = "Fields to return",
        description = """
            XO fields to return for each object, as a YAML list, for example `[id, name_label, power_state]`. Each task has its own default \
            fields, used when `fields` is not set: on large estates, ask only for what you need. `ListPools`, `ListHosts`, `ListBackupJobs` and `GetBackupLogs` return \
            the fields as XO sends them. `ListVms`, `ListTemplates`, `ListVmSnapshots` and `ListBackupArchives` only return fields known to the XO SDK model."""
    )
    @PluginProperty(group = "processing")
    private Property<List<String>> fields;

    @Schema(
        title = "XO filter",
        description = "XO live-filter expression applied by the server, for example `power_state:Running name_label:/^web/`."
    )
    @PluginProperty(group = "processing")
    private Property<String> filter;

    @Schema(
        title = "Maximum number of results",
        description = """
            Maximum number of objects to return, between 1 and 100000. Results are capped at 1000 by default: raise `limit` to get more. On a large estate, \
            use `fetchType: STORE` so the objects go to internal storage instead of the execution outputs."""
    )
    @Builder.Default
    @PluginProperty(group = "processing")
    private Property<Integer> limit = Property.ofValue(DEFAULT_LIMIT);

    @Schema(
        title = "Fetch type",
        description = """
            `FETCH` (default) returns all objects in `items`, `FETCH_ONE` returns the first one in `item`, `STORE` writes all of them to an ION file in \
            internal storage and returns its `uri` (use it for large estates), `NONE` only returns `size`."""
    )
    @Builder.Default
    @PluginProperty(group = "destination")
    private Property<FetchType> fetchType = Property.ofValue(FetchType.FETCH);

    protected abstract String defaultFields();

    // named in error messages, e.g. `list /vms`
    protected abstract String collectionPath();

    protected abstract Object fetch(RunContext runContext, XoClient client, String fields, String filter, Double limit) throws Exception;

    protected String effectiveFilter(RunContext runContext, String renderedFilter) throws Exception {
        return renderedFilter;
    }

    @Override
    public ListOutput run(RunContext runContext) throws Exception {
        var rFields = XoLists.render(runContext, fields, String.class, "fields").stream()
            .flatMap(entry -> Arrays.stream(entry.split(",")))
            .map(String::trim)
            .filter(field -> !field.isEmpty())
            .collect(Collectors.joining(","));
        if (rFields.isEmpty()) {
            rFields = defaultFields();
        }
        var effectiveFields = rFields;
        var rFilter = effectiveFilter(runContext, runContext.render(filter).as(String.class).orElse(null));
        var rLimit = runContext.render(limit).as(Integer.class).orElse(DEFAULT_LIMIT);
        if (rLimit < 1 || rLimit > MAX_LIMIT) {
            throw new IllegalArgumentException("'limit' must be between 1 and " + MAX_LIMIT + " but was " + rLimit);
        }
        var rFetchType = runContext.render(fetchType).as(FetchType.class).orElse(FetchType.FETCH);

        double rFetchLimit = rFetchType == FetchType.FETCH_ONE ? 1 : rLimit;

        try (var client = connect(runContext)) {
            Object fetched;
            try {
                fetched = fetch(runContext, client, effectiveFields, rFilter, rFetchLimit);
            } catch (ApiException e) {
                throw XoErrors.translate("list " + collectionPath(), e, StringUtils.isNotBlank(rFilter));
            }
            var items = XoItems.toItems(fetched, client.apiClient().getObjectMapper());
            runContext.logger().info("Xen Orchestra returned {} object(s)", items.size());
            if (rFetchType != FetchType.FETCH_ONE && items.size() >= rLimit) {
                runContext.logger().warn("The result reached the limit of {} objects and may be truncated: raise 'limit' to get more", rLimit);
            }

            var output = ListOutput.builder().size(items.size());
            switch (rFetchType) {
                case FETCH -> output.items(items);
                case FETCH_ONE -> output.item(items.isEmpty() ? null : items.getFirst());
                case STORE -> output.uri(store(runContext, items));
                case NONE -> {
                }
            }
            return output.build();
        }
    }

    // also used by the tasks that list something else than an XO collection
    public static URI store(RunContext runContext, List<Map<String, Object>> items) throws IOException {
        var file = runContext.workingDir().createTempFile(".ion").toFile();
        try (var out = Files.newOutputStream(file.toPath())) {
            for (var item : items) {
                FileSerde.write(out, item);
            }
        }
        return runContext.storage().putFile(file);
    }

    @Builder
    @Getter
    public static class ListOutput implements Output {
        @Schema(title = "Objects", description = "Returned objects. Set when `fetchType` is `FETCH`.")
        private final List<Map<String, Object>> items;

        @Schema(title = "First object", description = "First returned object, or null when nothing matched. Set when `fetchType` is `FETCH_ONE`.")
        private final Map<String, Object> item;

        @Schema(title = "Number of objects", description = "Number of objects returned by Xen Orchestra.")
        private final Integer size;

        @Schema(title = "Stored file", description = "Internal storage URI of the ION file holding all objects. Set when `fetchType` is `STORE`.")
        private final URI uri;
    }
}
