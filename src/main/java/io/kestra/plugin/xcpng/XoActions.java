package io.kestra.plugin.xcpng;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import org.apache.commons.lang3.StringUtils;
import tech.vates.xenorchestra.client.ApiException;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;

/**
 * Raw calls over the SDK's own HTTP client (same auth and TLS) for what the typed SDK methods lose:
 * the 202 body of {@code void} actions, and task results that are not a JSON object.
 */
public final class XoActions {
    public record Reply(int status, HttpHeaders headers, String body) {
    }

    private XoActions() {
    }

    /**
     * The spec documents only the {@code {"taskId"}} body of the 202 and no {@code Location} header, so the
     * body is read first and the header is the fallback.
     */
    public static String postForTaskId(XoClient client, String action, String path, Object body) {
        return XoErrors.call(action, () -> {
            var reply = checked(send(client, "POST", path, body));
            var taskId = parse(client, reply.body()).path("taskId");
            if (taskId.isTextual() && !taskId.asText().isBlank()) {
                return taskId.asText();
            }
            return XoLocations.taskId(reply.headers().map()).orElse(null);
        });
    }

    public static Reply send(XoClient client, String method, String path, Object body) throws ApiException {
        var apiClient = client.apiClient();
        try {
            var publisher = body == null
                ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(apiClient.getObjectMapper().writeValueAsString(body));
            var builder = HttpRequest.newBuilder(URI.create(apiClient.getBaseUri() + path))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .timeout(apiClient.getReadTimeout())
                .method(method, publisher);
            apiClient.getRequestInterceptor().accept(builder);

            var response = apiClient.getHttpClient().send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
            return new Reply(response.statusCode(), response.headers(), new String(response.body(), StandardCharsets.UTF_8));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ApiException(e);
        } catch (IOException e) {
            throw new ApiException(e);
        }
    }

    public static Reply checked(Reply reply) throws ApiException {
        if (reply.status() >= 300) {
            throw new ApiException(reply.status(), "", reply.headers(), reply.body());
        }
        return reply;
    }

    public static JsonNode parse(XoClient client, String body) {
        try {
            return client.apiClient().getObjectMapper().readTree(StringUtils.defaultIfBlank(body, "{}"));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(
                "Unexpected response from Xen Orchestra: the body is not valid JSON (" + StringUtils.abbreviate(body, 200) + "). Check that the 'url' points at Xen Orchestra and not at a proxy or login page."
            );
        }
    }
}
