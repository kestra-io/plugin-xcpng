package io.kestra.plugin.xcpng;

import com.fasterxml.jackson.databind.JsonNode;
import org.apache.commons.lang3.StringUtils;
import tech.vates.xenorchestra.client.ApiException;

import java.io.IOException;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;

/**
 * Posts an action whose SDK method is typed {@code void} (clone, snapshot). The SDK drops the 202 body
 * and the spec documents no {@code Location} header, so the task id is read from the JSON body first
 * and from the {@code Location} header as a fallback, over the SDK's own HTTP client (same auth and TLS).
 */
public final class XoActions {
    private XoActions() {
    }

    public static String postForTaskId(XoClient client, String action, String path, Object body) {
        return XoErrors.call(action, () -> post(client, path, body));
    }

    private static String post(XoClient client, String path, Object body) throws ApiException {
        var apiClient = client.apiClient();
        try {
            var builder = HttpRequest.newBuilder(URI.create(apiClient.getBaseUri() + path))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .timeout(apiClient.getReadTimeout())
                .POST(HttpRequest.BodyPublishers.ofString(apiClient.getObjectMapper().writeValueAsString(body)));
            apiClient.getRequestInterceptor().accept(builder);

            var response = apiClient.getHttpClient().send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
            var text = new String(response.body(), StandardCharsets.UTF_8);
            if (response.statusCode() >= 300) {
                throw new ApiException(response.statusCode(), "", response.headers(), text);
            }
            return taskId(response.headers().map(), apiClient.getObjectMapper().readTree(StringUtils.defaultIfBlank(text, "{}")));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ApiException(e);
        } catch (IOException e) {
            throw new ApiException(e);
        }
    }

    private static String taskId(Map<String, List<String>> headers, JsonNode json) {
        var fromBody = json.path("taskId");
        if (fromBody.isTextual() && !fromBody.asText().isBlank()) {
            return fromBody.asText();
        }
        return XoLocations.taskId(headers).orElse(null);
    }
}
