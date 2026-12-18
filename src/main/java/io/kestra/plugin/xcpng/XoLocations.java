package io.kestra.plugin.xcpng;

import org.apache.commons.lang3.StringUtils;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * The SDK types some actions as {@code void}, so the XO task id is only available in the
 * {@code Location: /rest/v0/tasks/<id>} header of the 202 response.
 */
public final class XoLocations {
    private static final Pattern TASK_LOCATION = Pattern.compile("/tasks/([^/?#]+)/?(?:[?#].*)?$");

    private XoLocations() {
    }

    public static Optional<String> taskId(String location) {
        if (StringUtils.isBlank(location)) {
            return Optional.empty();
        }
        var matcher = TASK_LOCATION.matcher(location.trim());
        return matcher.find() ? Optional.of(matcher.group(1)) : Optional.empty();
    }

    public static Optional<String> taskId(Map<String, List<String>> headers) {
        if (headers == null) {
            return Optional.empty();
        }
        return headers.entrySet().stream()
            .filter(entry -> "location".equalsIgnoreCase(entry.getKey()))
            .flatMap(entry -> entry.getValue().stream())
            .map(XoLocations::taskId)
            .flatMap(Optional::stream)
            .findFirst();
    }
}
