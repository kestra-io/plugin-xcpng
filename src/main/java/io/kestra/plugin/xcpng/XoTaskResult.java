package io.kestra.plugin.xcpng;

import java.util.Map;

/**
 * Final or current state of an XO task. {@code status} is the XO value: pending, success, failure or interrupted.
 */
public record XoTaskResult(String taskId, String status, Map<String, Object> result) {
    static final String PENDING = "pending";

    public static XoTaskResult pending(String taskId) {
        return new XoTaskResult(taskId, PENDING, Map.of());
    }

    /**
     * XO tasks that create an object (VM, snapshot, clone) put its id in the task result.
     */
    public String resultId() {
        var id = result.get("id");
        return id == null ? null : id.toString();
    }
}
