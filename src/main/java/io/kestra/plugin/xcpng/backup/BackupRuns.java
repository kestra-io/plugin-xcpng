package io.kestra.plugin.xcpng.backup;

import io.kestra.plugin.xcpng.XoActions;
import io.kestra.plugin.xcpng.XoClient;
import org.apache.commons.lang3.StringUtils;
import tech.vates.xenorchestra.client.ApiException;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * XO runs a schedule through two tasks: the REST action task (`run schedule`, always successful once the job is
 * started) and the `backup run` task that holds the real outcome. This finds the second one, or its backup log.
 */
final class BackupRuns {
    static final String BACKUP_TASK_NAME = "backup run";
    private static final Pattern SAFE_ID = Pattern.compile("[A-Za-z0-9_-]+");

    private BackupRuns() {
    }

    /**
     * The earliest `backup run` task of the schedule that started at or after the schedule run. The server-side filter
     * only narrows the list: the match is always checked here too, and an XO that rejects the filter gets an unfiltered list.
     */
    static Optional<String> findTask(XoClient client, String scheduleId, double runStart) throws ApiException {
        var tasks = SAFE_ID.matcher(scheduleId).matches() ? filteredTasks(client, scheduleId) : allTasks(client);
        return tasks.stream()
            .filter(task -> task.get("properties") instanceof Map<?, ?> properties
                && scheduleId.equals(properties.get("scheduleId"))
                && BACKUP_TASK_NAME.equals(properties.get("name")))
            .filter(task -> start(task) >= runStart)
            .min(Comparator.comparingDouble(BackupRuns::start))
            .map(task -> String.valueOf(task.get("id")));
    }

    private static List<Map<?, ?>> filteredTasks(XoClient client, String scheduleId) throws ApiException {
        try {
            return maps(XoActions.getCollection(client, "/tasks", "id,status,start,properties", "properties:(scheduleId:" + scheduleId + ")", null));
        } catch (ApiException e) {
            if (e.getCode() == 400 || e.getCode() >= 500) {
                return allTasks(client);
            }
            throw e;
        }
    }

    private static List<Map<?, ?>> allTasks(XoClient client) throws ApiException {
        return maps(XoActions.getCollection(client, "/tasks", "id,status,start,properties", null, null));
    }

    /**
     * The earliest backup log of the schedule that started at or after the schedule run. The log only shows up in XO
     * some seconds after the run, hence the caller's retry.
     */
    static Optional<Map<String, Object>> findLog(XoClient client, String scheduleId, double runStart) throws ApiException {
        var filter = SAFE_ID.matcher(scheduleId).matches() ? "scheduleId:" + scheduleId : null;
        return maps(XoActions.getCollection(client, "/backup-logs", "id,jobId,scheduleId,status,start,end,tasks", filter, null)).stream()
            .filter(log -> scheduleId.equals(log.get("scheduleId")))
            .filter(log -> start(log) >= runStart)
            .min(Comparator.comparingDouble(BackupRuns::start))
            .map(BackupRuns::typed);
    }

    static double start(Map<?, ?> node) {
        return node.get("start") instanceof Number number ? number.doubleValue() : Double.NEGATIVE_INFINITY;
    }

    /**
     * The message of the first failed step, deepest first: the task or log itself only says `failure`, the cause is in
     * the `result.message` of a nested task.
     */
    static Optional<String> failureMessage(Map<?, ?> node) {
        if (node.get("tasks") instanceof List<?> children) {
            for (var child : children) {
                if (child instanceof Map<?, ?> childMap) {
                    var message = failureMessage(childMap);
                    if (message.isPresent()) {
                        return message;
                    }
                }
            }
        }
        if ("failure".equals(node.get("status")) || "interrupted".equals(node.get("status"))) {
            var result = node.get("result");
            if (result instanceof Map<?, ?> map && map.get("message") != null && StringUtils.isNotBlank(map.get("message").toString())) {
                return Optional.of(map.get("message").toString());
            }
            if (result instanceof String text && StringUtils.isNotBlank(text)) {
                return Optional.of(text);
            }
        }
        return Optional.empty();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> typed(Map<?, ?> map) {
        return (Map<String, Object>) map;
    }

    private static List<Map<?, ?>> maps(List<Object> items) {
        return items.stream().filter(Map.class::isInstance).<Map<?, ?>>map(Map.class::cast).toList();
    }
}
