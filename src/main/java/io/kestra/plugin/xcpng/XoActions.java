package io.kestra.plugin.xcpng;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import org.apache.commons.lang3.StringUtils;
import tech.vates.xenorchestra.client.ApiClient;
import tech.vates.xenorchestra.client.ApiException;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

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
        return send(client, method, path, body, client.apiClient().getReadTimeout());
    }

    // the timeout is per request: the client's shared read timeout is also used by concurrent calls (abort on kill)
    public static Reply send(XoClient client, String method, String path, Object body, Duration timeout) throws ApiException {
        var apiClient = client.apiClient();
        try {
            var publisher = body == null
                ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(apiClient.getObjectMapper().writeValueAsString(body));
            var builder = HttpRequest.newBuilder(URI.create(apiClient.getBaseUri() + path))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .timeout(timeout)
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

    // raw JSON for the SDK models that cannot hold the payload; without `fields` XO answers with hrefs, so elements may be plain strings
    public static List<Object> getCollection(XoClient client, String path, String fields, String filter, Double limit) throws ApiException {
        return getCollection(client, path, fields, filter, limit, client.apiClient().getReadTimeout());
    }

    public static List<Object> getCollection(XoClient client, String path, String fields, String filter, Double limit, Duration timeout) throws ApiException {
        var query = new ArrayList<String>();
        query.add("fields=" + ApiClient.urlEncode(fields));
        if (StringUtils.isNotBlank(filter)) {
            query.add("filter=" + ApiClient.urlEncode(filter));
        }
        if (limit != null) {
            query.add("limit=" + limit.longValue());
        }

        return getList(client, path + "?" + String.join("&", query), timeout);
    }

    // a JSON array answered by an endpoint that takes no `fields`, such as a pool's missing patches
    public static List<Object> getList(XoClient client, String pathAndQuery) throws ApiException {
        return getList(client, pathAndQuery, client.apiClient().getReadTimeout());
    }

    private static List<Object> getList(XoClient client, String pathAndQuery, Duration timeout) throws ApiException {
        var json = parseBody(client, checked(send(client, "GET", pathAndQuery, null, timeout)), "a JSON list");
        if (!json.isArray()) {
            throw new IllegalStateException("Unexpected response from Xen Orchestra for " + StringUtils.substringBefore(pathAndQuery, "?") + ": expected a JSON list but got " + json.getNodeType() + ".");
        }
        return client.apiClient().getObjectMapper().convertValue(json, new TypeReference<List<Object>>() {
        });
    }

    public static Map<String, Object> getObject(XoClient client, String path) throws ApiException {
        return getObject(client, path, client.apiClient().getReadTimeout());
    }

    public static Map<String, Object> getObject(XoClient client, String path, Duration timeout) throws ApiException {
        var json = parseBody(client, checked(send(client, "GET", path, null, timeout)), "a JSON object");
        if (!json.isObject()) {
            throw new IllegalStateException("Unexpected response from Xen Orchestra for " + path + ": expected a JSON object but got " + json.getNodeType() + ".");
        }
        return client.apiClient().getObjectMapper().convertValue(json, new TypeReference<Map<String, Object>>() {
        });
    }

    private static JsonNode parseBody(XoClient client, Reply reply, String expected) {
        if (StringUtils.isBlank(reply.body())) {
            throw new IllegalStateException("Xen Orchestra returned an empty response where " + expected + " was expected. Check that the 'url' points at Xen Orchestra.");
        }
        return parse(client, reply.body());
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
