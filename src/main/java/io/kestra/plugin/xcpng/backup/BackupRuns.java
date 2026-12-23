package io.kestra.plugin.xcpng.backup;

import io.kestra.plugin.xcpng.XoActions;
import io.kestra.plugin.xcpng.XoClient;
import io.kestra.plugin.xcpng.XoOutage;
import org.apache.commons.lang3.StringUtils;
import tech.vates.xenorchestra.client.ApiException;

import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

// XO runs a schedule as a `run schedule` task that always succeeds, plus a `backup run` task and a backup log holding the real outcome
final class BackupRuns {
    static final String BACKUP_TASK_NAME = "backup run";
    private static final String TASK_FIELDS = "id,status,start,properties";
    private static final Pattern SAFE_ID = Pattern.compile("[A-Za-z0-9_-]+");

    private BackupRuns() {
    }

    // the server-side filters only narrow and bound the list: the match is checked here too, and an XO that rejects the filter gets a bounded fallback
    static Optional<String> findTask(XoClient client, String scheduleId, long runStart, Duration timeout) throws ApiException {
        var tasks = SAFE_ID.matcher(scheduleId).matches() ? filteredTasks(client, scheduleId, runStart, timeout) : tasks(client, startedSince(runStart), timeout);
        return tasks.stream()
            .filter(task -> task.get("properties") instanceof Map<?, ?> properties
                && scheduleId.equals(properties.get("scheduleId"))
                && BACKUP_TASK_NAME.equals(properties.get("name")))
            .filter(task -> start(task) >= runStart)
            .min(Comparator.comparingDouble(BackupRuns::start))
            .map(task -> String.valueOf(task.get("id")));
    }

    // a gateway error says nothing about the filter: it is left to the caller to retry
    private static List<Map<?, ?>> filteredTasks(XoClient client, String scheduleId, long runStart, Duration timeout) throws ApiException {
        try {
            return tasks(client, "properties:(scheduleId:" + scheduleId + ") " + startedSince(runStart), timeout);
        } catch (ApiException e) {
            if (e.getCode() == 400 || e.getCode() >= 500 && !XoOutage.isOutage(e)) {
                return tasks(client, startedSince(runStart), timeout);
            }
            throw e;
        }
    }

    // the log id is the `runJobId` of its `backup run` task, and it is not itself a task id
    static Optional<String> findTaskOfLog(XoClient client, String logId) throws ApiException {
        if (!SAFE_ID.matcher(logId).matches()) {
            return Optional.empty();
        }
        return tasks(client, "properties:(runJobId:" + logId + ")", client.apiClient().getReadTimeout()).stream()
            .filter(task -> task.get("properties") instanceof Map<?, ?> properties
                && logId.equals(String.valueOf(properties.get("runJobId")))
                && BACKUP_TASK_NAME.equals(properties.get("name")))
            .map(task -> String.valueOf(task.get("id")))
            .findFirst();
    }

    private static List<Map<?, ?>> tasks(XoClient client, String filter, Duration timeout) throws ApiException {
        return maps(XoActions.getCollection(client, "/tasks", TASK_FIELDS, filter, null, timeout));
    }

    private static String startedSince(long runStart) {
        return "start:>=" + runStart;
    }

    // no `tasks` field: the nested trees of every run of the schedule would be read each second, the full log is read once it ended
    static Optional<Map<String, Object>> findLog(XoClient client, String scheduleId, long runStart, Duration timeout) throws ApiException {
        var bound = startedSince(runStart);
        var filter = SAFE_ID.matcher(scheduleId).matches() ? "scheduleId:" + scheduleId + " " + bound : bound;
        return maps(XoActions.getCollection(client, "/backup-logs", "id,jobId,scheduleId,status,start,end", filter, null, timeout)).stream()
            .filter(log -> scheduleId.equals(log.get("scheduleId")))
            .filter(log -> start(log) >= runStart)
            .min(Comparator.comparingDouble(BackupRuns::start))
            .map(BackupRuns::typed);
    }

    static double start(Map<?, ?> node) {
        return node.get("start") instanceof Number number ? number.doubleValue() : Double.NEGATIVE_INFINITY;
    }

    // deepest first: the task or log itself only says `failure`, the cause is in the `result.message` of a nested task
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
