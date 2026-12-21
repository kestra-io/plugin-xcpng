package io.kestra.plugin.xcpng;

import com.fasterxml.jackson.databind.ObjectMapper;
import tech.vates.xenorchestra.client.ApiClient;

import java.net.http.HttpClient;

// the SDK builds a new HttpClient on every getHttpClient() call (one per *Api and per raw request): share a single one
final class XoApiClient extends ApiClient {
    private HttpClient httpClient;
    private boolean closed;

    XoApiClient(HttpClient.Builder builder, ObjectMapper mapper, String baseUri) {
        super(builder, mapper, baseUri);
    }

    // built on first use, so the timeouts set after construction are part of it
    @Override
    public synchronized HttpClient getHttpClient() {
        if (closed) {
            throw new IllegalStateException("The Xen Orchestra client is closed");
        }
        if (httpClient == null) {
            httpClient = super.getHttpClient();
        }
        return httpClient;
    }

    synchronized void closeHttpClient() {
        closed = true;
        if (httpClient != null) {
            httpClient.close();
        }
    }
}
