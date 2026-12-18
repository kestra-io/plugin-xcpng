package io.kestra.plugin.xcpng;

import java.util.Map;

/**
 * State of an XO task. {@code status} is pending, success, failure or interrupted. {@code result} is whatever XO
 * reports: an object, a plain value such as the id of a created object, or null.
 */
public record XoTaskResult(String taskId, String status, Object result) {
    static final String PENDING = "pending";

    public static XoTaskResult pending(String taskId) {
        return new XoTaskResult(taskId, PENDING, null);
    }

    public String resultId() {
        return switch (result) {
            case String id -> id;
            case Number id -> id.toString();
            case Map<?, ?> map when map.get("id") != null -> map.get("id").toString();
            case null, default -> null;
        };
    }
}
